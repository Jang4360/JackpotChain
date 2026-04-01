# 백엔드 애플리케이션 가이드

> 최종 수정일: 2026-03-31
> 기준: `BE-ssatto` 실제 구현 코드
> 범위: 현재 Spring Boot 애플리케이션이 실제로 수행하는 동작만 설명

## 기능 개요

`BE-ssatto`는 아래 4가지 통합 방식을 함께 사용하는 백엔드다.

1. JackpotChain 노드에 대한 직접 JSON-RPC 호출
2. PostgreSQL 기반 read model 및 업무 데이터 저장
3. Redis 기반 임시 상태, 캐시, 멱등성 키 저장
4. RabbitMQ 기반 블록 동기화 트리거 및 outbox 이벤트 발행

중요한 점은, 현재 구현에는 `/internal/new-block` 같은 **HTTP webhook 엔드포인트가 없다**는 것이다. 블록체인 노드 쪽 새 블록 이벤트 수신은 RabbitMQ `node.block.created` 소비로 구현되어 있다.

## 비즈니스 목표

백엔드는 두 종류의 데이터를 동시에 다뤄야 한다.

- 체인에서 즉시 읽어야 하는 실시간 상태
- 사용자 화면에서 빠르게 조회할 수 있도록 DB에 인덱싱해 둬야 하는 read model

따라서 지갑 잔액, UTXO, mempool, 노드 상태는 RPC 직접 조회를 사용하고, 지갑 활동 내역, 채굴 블록 목록, 로또 참여 내역, 로또 랭킹은 PostgreSQL read model을 사용한다.

## 인터페이스 계약

공개 API는 `/v1/**` 아래에 제공된다. 내부 구현 책임은 다음과 같이 나뉜다.

- `controller`: HTTP 요청/응답 처리, 파라미터 바인딩, 검증
- `service`: 비즈니스 규칙, 트랜잭션 경계, 통합 흐름 조합
- `repository`: JPA 영속성 처리
- `rpc`: JackpotChain JSON-RPC 어댑터
- `blockchain.service.BlockSyncListener`: RabbitMQ 기반 블록 이벤트 소비자
- `outbox.service.OutboxDispatcher`: outbox 테이블의 이벤트를 RabbitMQ로 발행하는 스케줄러

## 의존성

- PostgreSQL: JPA 엔티티 및 Flyway 스키마 저장소
- Redis: auth challenge, 멱등성 키, RPC fallback cache, Spring cache
- RabbitMQ: `jackpotchain.events` topic exchange
- JackpotChain RPC 노드: JSON-RPC over HTTP

## 비기능 요구사항

### 신뢰성

- read model 동기화는 `ReentrantLock`으로 중복 실행을 제한한다
- `syncToTip()`는 `REQUIRES_NEW` 트랜잭션으로 수행된다
- 블록 중복 동기화는 unique 제약과 `DataIntegrityViolationException` 처리로 흡수한다
- RabbitMQ 소비 실패는 재시도 후 DLQ로 보낸다

### 가용성

- RPC 클라이언트는 커넥션 풀, timeout, read retry, circuit breaker를 사용한다
- 일부 조회 RPC는 Redis에 저장된 마지막 성공값으로 fallback 한다
- read model이 잠시 늦어져도 잔액과 UTXO는 direct RPC로 계속 조회할 수 있다

### 성능

- `blockHash`, `block`, `dashboard`에 `@Cacheable`이 적용되어 있다
- 로또 개요와 대시보드 최근 블록 조회는 `CompletableFuture`로 fan-out 한다
- 채굴 목록과 지갑 활동 목록은 DB 인덱스 기반 페이지네이션으로 조회한다

### 확장성

- access token은 stateless JWT다
- refresh session은 DB에 저장된다
- 블록 인덱싱 결과는 append/update 중심의 read model이다
- 단, `syncToTip()`의 lock은 프로세스 로컬이므로 멀티 인스턴스 동기화 조정은 아직 구현되어 있지 않다

## 실제 통합 구조

### 1. direct RPC read 경로

아래 API는 요청 시점에 JackpotChain 노드로 직접 조회한다.

| API | 서비스 | 호출 RPC |
| --- | --- | --- |
| `GET /v1/blockchain/dashboard` | `BlockchainQueryService.getDashboard` | `getblockchaininfo`, `getpeerinfo`, `getmempoolinfo`, `getblockhash`, `getblock` |
| `GET /v1/blockchain/blocks/{height}` | `BlockchainQueryService.getBlockDetail` | `getblockhash`, `getblock` |
| `GET /v1/blockchain/mempool/transactions` | `BlockchainQueryService.getMempoolTransactions` | `getrawmempool(true)` |
| `GET /v1/wallet` | `WalletService.getWallets` | `getbalances(address)` |
| `GET /v1/wallet/{address}/utxos` | `WalletService.getUtxos` | `listunspent(address)` |
| `GET /v1/exchange/info` | `ExchangeService.getExchangeInfo` | `getbalances(address)`, `getexchangeinfo` |
| `GET /v1/lotto` | `LottoService.getOverview` | `getbalances(address)`, `getjackpotpool`, `getlottoinfo` |
| `GET /v1/lotto/entries/{commitHash}/claim-context` | `LottoService.getClaimContext` | `getblockcount`, `lottocheckresult(commitHash)`, `listpoolunspent` |
| `GET /v1/lotto/entries/{commitHash}/result` | `LottoService.getResult` | `getblockcount`, 필요 시 `getblockhash(targetHeight)` |

### 2. direct RPC write 경로

아래 API는 노드에 직접 상태 변경 요청을 보낸다.

| API | 서비스 | 호출 RPC |
| --- | --- | --- |
| `POST /v1/wallet` with `grantOnboardingReward=true` | `WalletService.createWallet` | `grantonboardingreward(address)` |
| `POST /v1/exchange/jack-to-pot` | `ExchangeService.exchangeJackToPot` | `getexchangeinfo`, `sendrawtransaction(signedTxHex)` |
| `POST /v1/lotto/commit` | `LottoService.commit` | `sendrawtransaction(signedTxHex)` |
| `POST /v1/lotto/claim` | `LottoService.claim` | `getblockcount`, `sendrawtransaction(signedTxHex)` |

### 3. MQ 기반 블록 수신 경로

블록체인 노드 이벤트는 HTTP webhook이 아니라 RabbitMQ를 통해 Spring으로 들어온다.

| 생산자 | Exchange | Routing Key | Queue | 소비자 |
| --- | --- | --- | --- | --- |
| JackpotChain node | `jackpotchain.events` | `node.block.created` | `block.sync.queue` | `BlockSyncListener.onBlockCreated` |

처리 흐름은 아래와 같다.

1. `BlockSyncListener`가 `node.block.created` 메시지를 소비한다
2. `BlockchainReadModelSyncService.syncToTip()`를 호출한다
3. `jackpot_pool.last_synced_height`와 현재 체인 높이를 비교한다
4. 누락된 높이마다 다음 RPC를 호출한다
   - `getblockcount`
   - `getblockhash(height)`
   - `getblock(blockHash, 2)` via `getIndexedBlock`
5. 블록, 트랜잭션, 로또 관련 read model을 PostgreSQL에 기록한다
6. 로또 결과와 잭팟 풀 집계를 갱신한다
7. 신규 블록이면 outbox 이벤트도 함께 저장한다

실패 처리:

- listener는 최대 3회 재시도한다
- 계속 실패하면 `block.sync.queue.dlq`로 이동한다
- 중복 메시지는 블록 unique 제약으로 방어한다

### 4. Spring 내부 outbox 발행 경로

백엔드는 자기 내부 이벤트도 outbox 패턴으로 RabbitMQ에 발행한다.

1. `BlockchainReadModelSyncService.syncBlock()`가 `outbox_events`에 row를 INSERT 한다
   - `event_type = block.synced`
   - `routing_key = spring.block.synced`
2. `OutboxDispatcher.dispatch()`가 1초마다 pending row를 조회한다
3. `jackpotchain.events` exchange로 발행한다
4. 성공 시 `PROCESSED`, 실패 시 `FAILED`로 마킹한다

이 경로는 Spring -> RabbitMQ 발행이며, 노드 -> Spring 수신 경로와는 다르다.

## API별 저장소 및 통합 분류

### 인증 API

| API | PostgreSQL | Redis | RPC | MQ |
| --- | --- | --- | --- | --- |
| `POST /v1/auth/challenge` | `wallet` 조회 | `auth:challenge:{challengeId}` TTL 저장 | 없음 | 없음 |
| `POST /v1/auth/verify` | `wallet` 조회, `auth_refresh_session` INSERT | challenge 조회/used 갱신/실패 시 삭제 | 없음 | 없음 |
| `POST /v1/auth/refresh` | `auth_refresh_session` 조회 및 UPDATE | 없음 | 없음 | 없음 |
| `POST /v1/auth/logout` | `auth_refresh_session.revoked_at` UPDATE | 없음 | 없음 | 없음 |

보충:

- auth challenge는 Redis에만 저장된다
- refresh token 원문은 DB에 저장하지 않고 SHA-256 hash만 저장한다

### 지갑 API

| API | PostgreSQL | Redis | RPC | MQ |
| --- | --- | --- | --- | --- |
| `POST /v1/wallet` | `wallet` INSERT, 필요 시 reward 관련 컬럼 UPDATE | 없음 | onboarding reward 요청 시 `grantonboardingreward` | 없음 |
| `GET /v1/wallet` | `wallet` 조회 | 없음 | `getbalances` | 없음 |
| `GET /v1/wallet/{address}/activities` | `wallet_activity`, `wallet` 조회 | 없음 | 없음 | MQ로 적재된 read model에 의존 |
| `GET /v1/wallet/{address}/utxos` | 지갑 존재 여부 확인용 `wallet` 조회 | 없음 | `listunspent` | 없음 |

### 교환 API

| API | PostgreSQL | Redis | RPC | MQ |
| --- | --- | --- | --- | --- |
| `GET /v1/exchange/info` | 없음 | 없음 | `getbalances`, `getexchangeinfo` | 없음 |
| `POST /v1/exchange/jack-to-pot` | 요청 시점 DB 저장 없음 | 없음 | `getexchangeinfo`, `sendrawtransaction` | MQ를 거치지 않고 즉시 RPC 제출, 이후 체인 포함 결과가 block sync에서 `transaction`, `wallet_activity`로 반영 |

### 로또 API

| API | PostgreSQL | Redis | RPC | MQ |
| --- | --- | --- | --- | --- |
| `GET /v1/lotto` | 없음 | 없음 | `getbalances`, `getjackpotpool`, `getlottoinfo` | 없음 |
| `POST /v1/lotto/commit` | 요청 시점 DB 저장 없음 | `lotto:idem:{idempotencyKey}` 24시간 저장 | `sendrawtransaction` | MQ를 거치지 않고 즉시 RPC 제출, 이후 체인 포함 결과가 block sync에서 `transaction`, `lotto_entry`, `wallet_activity`로 반영 |
| `POST /v1/lotto/claim` | `lotto_entry` 조회만 수행, 요청 시점 DB update 없음 | 없음 | `getblockcount`, `sendrawtransaction` | MQ를 거치지 않고 즉시 RPC 제출, 이후 체인 포함 결과가 block sync에서 `transaction`, `lotto_entry`, `wallet_activity`, `lotto_ranking`으로 반영 |
| `GET /v1/lotto/entries` | `syncToTip()` 후 `lotto_entry` 조회 | 없음 | `getblockcount` | 필요 시 누락 블록을 MQ 없이 직접 끌어와 sync |
| `GET /v1/lotto/entries/{commitHash}/result` | `syncToTip()` 후 `lotto_entry` 조회 | 없음 | `getblockcount`, 필요 시 `getblockhash` | 위와 동일 |
| `GET /v1/lotto/entries/{commitHash}/claim-context` | `syncToTip()` 후 `lotto_entry` 조회 | 없음 | `getblockcount`, `lottocheckresult`, `listpoolunspent` | 위와 동일 |
| `GET /v1/lotto/ranking` | `lotto_ranking` 조회 | 없음 | 없음 | MQ 기반 read model에 간접 의존 |

### 블록체인 / 채굴 API

| API | PostgreSQL | Redis | RPC | MQ |
| --- | --- | --- | --- | --- |
| `GET /v1/blockchain/dashboard` | 없음 | Spring cache `dashboard`, 일부 RPC fallback cache 사용 | `getblockchaininfo`, `getpeerinfo`, `getmempoolinfo`, `getblockhash`, `getblock` | 없음 |
| `GET /v1/blockchain/blocks/{height}` | 없음 | Spring cache `blockHash`, `block` | `getblockhash`, `getblock` | 없음 |
| `GET /v1/blockchain/mempool/transactions` | 없음 | 없음 | `getrawmempool(true)` | 없음 |
| `GET /v1/mining/blocks` | `block` 조회 | 없음 | 없음 | MQ 기반 read model에 간접 의존 |

### 학습 API

| API | PostgreSQL | Redis | RPC | MQ |
| --- | --- | --- | --- | --- |
| `GET /v1/learning/overview` | `learning_progress`, `learning_badge`, `learning_reward` 조회 | 없음 | 없음 | 없음 |
| `GET /v1/learning/stages/{stage}` | `learning_progress` 조회 | 없음 | 없음 | 없음 |
| `POST /v1/learning/modules/{module}/complete` | `learning_progress`, `learning_reward`, 필요 시 `learning_badge` 저장 | 없음 | 없음 | 없음 |
| `GET /v1/learning/report` | `learning_report` 조회 | 없음 | 없음 | 없음 |
| `POST /v1/learning/report/generate` | `learning_report`, 필요 시 `learning_reward`, `learning_badge` 저장 | 없음 | 없음 | 없음 |

## PostgreSQL read model write 경로

아래 테이블들은 요청 API가 직접 쓰는 것이 아니라, 블록 동기화 시점에 채워진다. 이 동기화는 RabbitMQ 메시지 소비 또는 로또 조회 API 내부 `syncToTip()` 호출로 실행될 수 있다.

| 테이블 | 저장 트리거 | 원천 데이터 |
| --- | --- | --- |
| `block` | 누락 블록 높이 발견 시 | `getblockhash` + `getblock(..., 2)` |
| `transaction` | 동기화 대상 블록의 각 트랜잭션 | `getblock(..., 2)` |
| `wallet_activity` | exchange / lotto 관련 트랜잭션 발견 시 | 인덱싱된 블록 트랜잭션 |
| `lotto_entry` | version `3` 로또 commit 트랜잭션 발견 시 | 인덱싱된 블록 트랜잭션 |
| `lotto_entry` 업데이트 | 로또 결과 refresh 또는 claim 반영 시 | `lottocheckresult` |
| `jackpot_pool` | `syncToTip()` 종료 시 | `getjackpotpool` + 로컬 집계 |
| `lotto_ranking` | `refreshTopRankings()` 실행 시 | 로컬 DB 상태 |
| `outbox_events` | 신규 블록 저장 시 | 로컬 sync 트랜잭션 |

중요한 한계:

- version `1` 일반 전송 트랜잭션은 `transaction`에는 저장되지만, 현재 구현에는 이를 `wallet_activity`로 만드는 분기가 없다
- `wallet_activity`는 현재 `EXCHANGE`, `LOTTO_COMMIT`, `LOTTO_CLAIM`만 실제로 적재된다

## Redis 사용처

현재 Redis는 4가지 용도로 사용된다.

### 1. 인증 challenge 저장소

- key 패턴: `auth:challenge:{challengeId}`
- writer: `AuthService.createChallenge`
- reader/updater: `AuthService.verifyChallenge`
- TTL: challenge 만료 시각 기준

### 2. 로또 멱등성 키

- key 패턴: `lotto:idem:{idempotencyKey}`
- writer: `LottoService.commit`
- reader: `LottoService.commit`
- TTL: 24시간

### 3. RPC fallback cache

- key 패턴: `rpc:fallback:{method}`
- writer: `JackpotChainHttpRpcClient.cacheReadResult`
- reader: `getBlockCount`, `getLottoInfo`, `getJackpotPool` fallback 경로
- TTL: 10분

### 4. Spring cache

- cache 이름과 TTL:
  - `blockHash`: 10분
  - `block`: 10분
  - `dashboard`: 3초

## 실제 JSON-RPC 메서드 매핑

| Java 메서드 | JSON-RPC 메서드 | 사용 위치 |
| --- | --- | --- |
| `getBlockCount()` | `getblockcount` | sync, 로또 claim/result/context |
| `getBlockchainInfo()` | `getblockchaininfo` | dashboard, node status |
| `getBalances(address)` | `getbalances` | wallet list, exchange info, lotto overview |
| `listUnspent(address)` | `listunspent` | wallet UTXO API |
| `listPoolUnspent()` | `listpoolunspent` | lotto claim-context |
| `getBlockHash(height)` | `getblockhash` | dashboard, block detail, sync, partial lotto result |
| `getBlock(hash)` | `getblock(hash, 1)` | dashboard, block detail |
| `getIndexedBlock(hash)` | `getblock(hash, 2)` | block sync |
| `getLottoInfo()` | `getlottoinfo` | lotto overview |
| `getJackpotPool()` | `getjackpotpool` | lotto overview, sync |
| `getPeerInfo()` | `getpeerinfo` | dashboard, node status |
| `getMempoolTransactionCount()` | `getmempoolinfo` | dashboard, node status |
| `getRawMempool()` | `getrawmempool(true)` | mempool API |
| `checkLottoResult(commitHash)` | `lottocheckresult` | sync, claim-context |
| `getExchangeInfo()` | `getexchangeinfo` | exchange info, exchange submit |
| `grantOnboardingPotReward(address)` | `grantonboardingreward` | wallet onboarding reward |
| `sendRawTransaction(hex)` | `sendrawtransaction` | exchange submit, lotto commit, lotto claim |

## 기존 문서와 달랐던 점

- Spring에 구현된 HTTP webhook 엔드포인트는 없다
- 블록 수신은 RabbitMQ `node.block.created` 기반이다
- `jackpot_pool`은 JACK/POT 분리 잔액 테이블이 아니다
- 일부 read model 갱신은 백그라운드만이 아니라 로또 조회 API 내부 `syncToTip()`로도 수행된다
- `wallet_activity`는 현재 transfer, mining 이벤트를 실제로 적재하지 않는다

## 정리

이 문서는 `BE-ssatto`의 controller, service, entity, migration, Redis 사용처, RabbitMQ 설정, JSON-RPC 클라이언트 구현을 기준으로 다시 작성했다. 이후 코드가 변경되면 이전 설계 문서를 참고하기보다 같은 소스 기준으로 다시 동기화하는 것이 안전하다.
