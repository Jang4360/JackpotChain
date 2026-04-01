# ERD

> 최종 수정일: 2026-03-31
> 기준: `BE-ssatto` JPA 엔티티 + Flyway 마이그레이션
> 주의: 과거 설계 문서가 아니라 현재 구현된 스키마를 설명한다

## 기능 개요

현재 백엔드는 아래 3종류의 상태를 저장한다.

1. HTTP API가 직접 생성하는 업무 데이터
2. RabbitMQ 기반 블록 동기화로 적재되는 블록체인 read model
3. 인증 세션, 학습 진행도, outbox 발행 상태 같은 운영 데이터

현재 구현은 HTTP webhook 테이블 흐름을 사용하지 않는다. 블록체인 인덱싱은 RabbitMQ 기반 `syncToTip()`와 일부 로또 조회 API 내부 강제 sync로 수행된다.

## 비즈니스 목표

- 잔액과 UTXO는 체인 원본을 그대로 조회하고 DB에 저장하지 않는다
- 화면 조회에 필요한 블록/트랜잭션/로또 결과는 read model로 저장한다
- 인증 세션은 서버에서 통제 가능한 최소 정보만 저장한다
- DB commit과 MQ 발행 사이 유실을 줄이기 위해 outbox 테이블을 사용한다

## 인터페이스 계약

### 데이터 원천 분리

| 구분 | PostgreSQL 저장 | Redis 저장 | 노드 직접 조회 |
| --- | --- | --- | --- |
| 지갑 메타데이터 | 예 | 아니오 | 아니오 |
| 인증 challenge | 아니오 | 예 | 아니오 |
| refresh session | 예 | 아니오 | 아니오 |
| 지갑 잔액 / UTXO | 아니오 | 아니오 | 예 |
| 블록/트랜잭션/로또 read model | 예 | 아니오 | sync 시 RPC로 수집 |
| RPC fallback / Spring cache | 아니오 | 예 | 성공한 RPC 응답 기반 |

### 노드 -> 백엔드 수신 계약

| 생산자 | Exchange | Routing Key | Queue | 백엔드 소비자 |
| --- | --- | --- | --- | --- |
| JackpotChain node | `jackpotchain.events` | `node.block.created` | `block.sync.queue` | `BlockSyncListener` |

## 의존성

- PostgreSQL
- Redis
- RabbitMQ
- JackpotChain JSON-RPC 노드

## 비기능 요구사항

### 신뢰성

- block, transaction 등에는 unique 제약이 있어 중복 인덱싱을 막는다
- auth session은 revoke 가능하며 refresh token은 hash로 저장된다
- outbox row를 통해 MQ 발행 의도를 DB에 먼저 남긴다

### 가용성

- read model이 늦어도 direct RPC 조회 API는 계속 동작할 수 있다
- 일부 RPC 조회는 Redis fallback 값을 사용할 수 있다

### 성능

- 지갑 활동, 채굴 이력, 로또 이력, 랭킹은 인덱싱된 DB 테이블을 이용한다
- block, blockHash, dashboard는 Redis 기반 Spring cache를 사용한다

### 확장성

- 체인 잔액을 DB에 복제하지 않아 저장소 왜곡을 줄인다
- read model은 append/update 중심 구조다
- Redis 키는 TTL로 정리된다

## 테이블 목록

### PostgreSQL 테이블

| 테이블 | 역할 | 주요 writer |
| --- | --- | --- |
| `wallet` | 지갑 메타데이터 및 온보딩 보상 상태 | wallet API |
| `auth_refresh_session` | refresh session 저장 | auth API |
| `block` | 인덱싱된 블록 read model | block sync |
| `transaction` | 인덱싱된 트랜잭션 read model | block sync |
| `wallet_activity` | 지갑 활동 이력 | block sync |
| `lotto_entry` | 로또 참여/결과/클레임 read model | block sync |
| `jackpot_pool` | 잭팟 집계 스냅샷 단일 row | block sync |
| `lotto_ranking` | 로또 당첨 랭킹 | sync 내부 랭킹 갱신 |
| `learning_progress` | 모듈별 학습 진행도 | learning API |
| `learning_badge` | 획득한 학습 배지 | learning API |
| `learning_reward` | 학습 보상 기록 | learning API |
| `learning_report` | 생성된 학습 리포트 | learning API |
| `outbox_events` | Spring 내부 MQ 발행 대기/완료 이벤트 | block sync + dispatcher |

### Redis 키

| 키 / 캐시 | 역할 | writer |
| --- | --- | --- |
| `auth:challenge:{challengeId}` | 인증 challenge JSON + TTL | auth API |
| `lotto:idem:{idempotencyKey}` | 로또 commit 멱등성 키 | lotto commit API |
| `rpc:fallback:{method}` | 마지막 성공 RPC 응답 fallback | RPC client |
| cache `blockHash` | `getblockhash` 결과 캐시 | RPC client |
| cache `block` | `getblock` 결과 캐시 | RPC client |
| cache `dashboard` | dashboard 응답 캐시 | blockchain query service |

## 테이블 정의

### 1. `wallet`

기준: `V1__init_schema.sql`, `V5__add_wallet_onboarding_reward_columns.sql`

| 컬럼 | 타입 | Key | Null | 설명 |
| --- | --- | --- | --- | --- |
| `id` | `bigserial` | PK | N | 내부 식별자 |
| `address` | `varchar(64)` | UQ | N | 블록체인 지갑 주소 |
| `nickname` | `varchar(50)` |  | Y | 사용자 닉네임 |
| `wallet_color` | `varchar(20)` |  | N | 지갑 색상 식별자 |
| `created_at` | `timestamp` |  | N | 메타데이터 생성 시각 |
| `onboarding_reward_granted` | `boolean` |  | N | 온보딩 1 POT 지급 여부 |
| `onboarding_reward_tx_id` | `varchar(64)` |  | Y | 온보딩 지급 tx id |
| `onboarding_reward_granted_at` | `timestamp` |  | Y | 온보딩 지급 시각 |

메모:

- 실제 JACK/POT 잔액은 저장하지 않는다
- reward 관련 컬럼은 RPC 성공 후에만 반영된다

### 2. `auth_refresh_session`

기준: `V3__add_auth_refresh_session.sql`

| 컬럼 | 타입 | Key | Null | 설명 |
| --- | --- | --- | --- | --- |
| `id` | `bigserial` | PK | N | 내부 식별자 |
| `session_handle` | `varchar(80)` | UQ | N | 프론트에서 사용하는 세션 핸들 |
| `wallet_address` | `varchar(64)` | FK, IDX | N | 인증된 지갑 주소 |
| `refresh_token_hash` | `varchar(128)` |  | N | refresh token SHA-256 hash |
| `expires_at` | `timestamp` | IDX | N | 세션 만료 시각 |
| `created_at` | `timestamp` |  | N | 생성 시각 |
| `revoked_at` | `timestamp` |  | Y | 폐기 시각 |

관계:

- `wallet.address` 1:N `auth_refresh_session.wallet_address`

### 3. `block`

기준: `V1__init_schema.sql`

| 컬럼 | 타입 | Key | Null | 설명 |
| --- | --- | --- | --- | --- |
| `id` | `bigserial` | PK | N | 내부 블록 row id |
| `height` | `bigint` | UQ | N | 블록 높이 |
| `hash` | `varchar(64)` | UQ | N | 블록 해시 |
| `prev_hash` | `varchar(64)` |  | N | 이전 블록 해시 |
| `version` | `varchar(16)` |  | N | 블록 버전 hex |
| `mined_at` | `timestamp` |  | N | 블록 timestamp |
| `mining_elapsed` | `integer` |  | Y | 현재 구현에서는 sync 시 `0` 저장 |
| `difficulty` | `varchar(20)` |  | N | 난이도 표시 문자열 |
| `nonce` | `bigint` |  | N | nonce |
| `miner_address` | `varchar(64)` |  | Y | 채굴자 주소 |
| `reward_jack` | `bigint` |  | N | 기본 블록 보상 |
| `fee_reward_jack` | `bigint` |  | N | 수수료 보상 |
| `tx_count` | `integer` |  | N | 트랜잭션 수 |
| `is_main_chain` | `boolean` |  | N | 메인체인 여부 |

메모:

- row는 `BlockchainReadModelSyncService.syncBlock()`에서 생성된다
- dashboard API는 이 테이블이 아니라 direct RPC를 사용한다

### 4. `transaction`

기준: `V1__init_schema.sql`

| 컬럼 | 타입 | Key | Null | 설명 |
| --- | --- | --- | --- | --- |
| `id` | `bigserial` | PK | N | 내부 트랜잭션 row id |
| `tx_id` | `varchar(64)` | UQ | N | 트랜잭션 해시 |
| `block_id` | `bigint` | FK | N | 소속 블록 |
| `tx_version` | `integer` |  | N | 체인 tx version |
| `from_address` | `varchar(64)` |  | Y | 현재 구현상 첫 output 주소를 사용 |
| `to_address` | `varchar(64)` |  | Y | 현재 구현상 첫 output 주소를 사용 |
| `jack_amount` | `bigint` |  | N | output JACK 합 |
| `pot_amount` | `bigint` |  | N | output POT 합 |
| `created_at` | `timestamp` |  | N | 블록 시각 기준 생성 시각 |

관계:

- `block.id` 1:N `transaction.block_id`

구현 주의:

- 현재 sync 코드는 input/output을 분리해서 sender/receiver를 계산하지 않는다
- `from_address`, `to_address` 모두 `resolvePrimaryAddress(outputs)` 결과를 넣는다

### 5. `wallet_activity`

기준: `V1__init_schema.sql`

| 컬럼 | 타입 | Key | Null | 설명 |
| --- | --- | --- | --- | --- |
| `id` | `bigserial` | PK | N | 활동 row id |
| `wallet_address` | `varchar(64)` | FK | N | 지갑 주소 |
| `type` | `varchar(20)` |  | N | `WalletActivityType` enum 값 |
| `description` | `varchar(200)` |  | N | 화면 표시용 설명 |
| `jack_amount` | `bigint` |  | Y | JACK 변화량 |
| `pot_amount` | `bigint` |  | Y | POT 변화량 |
| `tx_id` | `varchar(64)` | FK | Y | 연관 tx id |
| `created_at` | `timestamp` |  | N | 활동 시각 |

관계:

- `wallet.address` 1:N `wallet_activity.wallet_address`
- `transaction.tx_id` 1:N `wallet_activity.tx_id`

실제 writer:

- 현재 `POST /v1/wallet`는 `WALLET_CREATED` row를 만들지 않는다
- 현재 block sync가 실제로 쓰는 타입은 아래 3개다
  - `EXCHANGE`
  - `LOTTO_COMMIT`
  - `LOTTO_CLAIM`
- `TRANSFER`, `MINING`은 enum에는 있지만 현재 구현상 적재되지 않는다

### 6. `lotto_entry`

기준: `V1__init_schema.sql`

| 컬럼 | 타입 | Key | Null | 설명 |
| --- | --- | --- | --- | --- |
| `id` | `bigserial` | PK | N | 내부 식별자 |
| `commit_hash` | `varchar(64)` | FK, UQ | N | commit tx id |
| `wallet_address` | `varchar(64)` | FK | N | 참여 지갑 주소 |
| `chosen_numbers` | `varchar(50)` |  | N | OP_RETURN에서 추출한 번호 문자열 |
| `jackpot_snapshot` | `bigint` |  | N | commit 시점 스냅샷, 현재 구현은 `0` 저장 |
| `commit_block_height` | `bigint` |  | N | commit 블록 높이 |
| `result_numbers` | `varchar(50)` |  | Y | 결과 번호 문자열 |
| `match_count` | `integer` |  | Y | 일치 개수 |
| `status` | `varchar(10)` |  | N | `DRAWING`, `WINNING`, `LOSING`, `EXPIRED` |
| `reward_jack` | `bigint` |  | Y | JACK 보상 |
| `claim_tx_id` | `varchar(64)` | FK | Y | claim tx id |
| `claimable_from_height` | `bigint` |  | N | claim 가능 시작 높이 |
| `claimable_until_height` | `bigint` |  | N | claim 가능 종료 높이 |
| `created_at` | `timestamp` |  | N | commit 시각 |
| `claimed_at` | `timestamp` |  | Y | claim 시각 |

관계:

- `transaction.tx_id` 1:1 `lotto_entry.commit_hash`
- `wallet.address` 1:N `lotto_entry.wallet_address`
- `transaction.tx_id` 1:N `lotto_entry.claim_tx_id`

실제 동작:

- version `3` tx가 sync 중 발견될 때 row가 생성된다
- 결과 및 claim 관련 필드는 `refreshLottoEntries()`와 claim sync에서 갱신된다

### 7. `jackpot_pool`

기준: `V1__init_schema.sql`

| 컬럼 | 타입 | Key | Null | 설명 |
| --- | --- | --- | --- | --- |
| `id` | `bigint` | PK | N | singleton row, 항상 `1` |
| `balance_jack` | `bigint` |  | N | `getjackpotpool` 기준 잭팟 잔액 |
| `total_entries` | `bigint` |  | N | 총 참여 수 |
| `total_winners` | `bigint` |  | N | 총 당첨 수 |
| `last_synced_height` | `bigint` |  | N | 마지막 sync 완료 높이 |
| `updated_at` | `timestamp` |  | N | 갱신 시각 |

메모:

- 과거 문서와 달리 `balance_pot`, `synced_at`, `block_height` 컬럼은 없다
- 이 테이블은 잭팟 스냅샷이면서 동시에 sync checkpoint 역할도 한다

### 8. `lotto_ranking`

기준: `V1__init_schema.sql`

| 컬럼 | 타입 | Key | Null | 설명 |
| --- | --- | --- | --- | --- |
| `id` | `bigserial` | PK | N | 내부 식별자 |
| `rank` | `integer` | UQ | N | 순위 |
| `wallet_address` | `varchar(64)` | FK | N | 당첨 지갑 주소 |
| `commit_hash` | `varchar(64)` | FK, UQ | N | 당첨된 lotto entry |
| `match_count` | `integer` |  | N | 일치 개수 |
| `reward_jack` | `bigint` |  | N | JACK 보상 |
| `claimed_at` | `timestamp` |  | N | claim 시각 |
| `updated_at` | `timestamp` |  | N | 갱신 시각 |

관계:

- `wallet.address` 1:N `lotto_ranking.wallet_address`
- `lotto_entry.commit_hash` 1:1 `lotto_ranking.commit_hash`

### 9. `learning_progress`

기준: `V4__add_learning_tables.sql`

| 컬럼 | 타입 | Key | Null | 설명 |
| --- | --- | --- | --- | --- |
| `id` | `bigserial` | PK | N | 내부 식별자 |
| `wallet_address` | `varchar(64)` | FK | N | 지갑 주소 |
| `stage` | `integer` |  | N | 단계 번호 |
| `module` | `varchar(50)` | wallet 기준 UQ | N | 모듈 id |
| `status` | `varchar(20)` |  | N | 진행 상태 |
| `total_attempts` | `integer` |  | N | 시도 횟수 |
| `correct_count` | `integer` |  | N | 정답 수 |
| `wrong_categories` | `text` |  | Y | 취약 카테고리 |
| `time_spent_ms` | `bigint` |  | N | 소요 시간 |
| `score` | `integer` |  | N | 점수 |
| `completed_at` | `timestamp` |  | Y | 완료 시각 |
| `created_at` | `timestamp` |  | N | 생성 시각 |

### 10. `learning_badge`

기준: `V4__add_learning_tables.sql`

| 컬럼 | 타입 | Key | Null | 설명 |
| --- | --- | --- | --- | --- |
| `id` | `bigserial` | PK | N | 내부 식별자 |
| `wallet_address` | `varchar(64)` | FK | N | 지갑 주소 |
| `badge_type` | `varchar(50)` | wallet 기준 UQ | N | 배지 코드 |
| `earned_at` | `timestamp` |  | N | 획득 시각 |

### 11. `learning_reward`

기준: `V4__add_learning_tables.sql`

| 컬럼 | 타입 | Key | Null | 설명 |
| --- | --- | --- | --- | --- |
| `id` | `bigserial` | PK | N | 내부 식별자 |
| `wallet_address` | `varchar(64)` | FK | N | 지갑 주소 |
| `reward_type` | `varchar(30)` |  | N | 보상 유형 |
| `jack_amount` | `bigint` |  | N | 보상 양 |
| `module` | `varchar(50)` |  | Y | 연관 모듈 |
| `created_at` | `timestamp` |  | N | 생성 시각 |

### 12. `learning_report`

기준: `V4__add_learning_tables.sql`

| 컬럼 | 타입 | Key | Null | 설명 |
| --- | --- | --- | --- | --- |
| `id` | `bigserial` | PK | N | 내부 식별자 |
| `wallet_address` | `varchar(64)` | UQ, FK | N | 지갑 주소 |
| `security_score` | `integer` |  | N | 영역 점수 |
| `transaction_score` | `integer` |  | N | 영역 점수 |
| `network_score` | `integer` |  | N | 영역 점수 |
| `consensus_score` | `integer` |  | N | 영역 점수 |
| `token_economy_score` | `integer` |  | N | 영역 점수 |
| `fairness_score` | `integer` |  | N | 영역 점수 |
| `overall_grade` | `varchar(10)` |  | Y | GOLD/SILVER/BRONZE |
| `total_time_ms` | `bigint` |  | N | 전체 소요 시간 |
| `certificate_issued_at` | `timestamp` |  | Y | 리포트 발급 시각 |
| `updated_at` | `timestamp` |  | N | 최종 갱신 시각 |

### 13. `outbox_events`

기준: `V6__add_outbox_events.sql`

| 컬럼 | 타입 | Key | Null | 설명 |
| --- | --- | --- | --- | --- |
| `id` | `uuid` | PK | N | 이벤트 id |
| `event_type` | `varchar(100)` |  | N | 논리 이벤트 이름 |
| `routing_key` | `varchar(200)` |  | N | RabbitMQ routing key |
| `payload` | `text` |  | N | JSON payload |
| `status` | `varchar(20)` | partial IDX | N | `PENDING`, `PROCESSED`, `FAILED` |
| `created_at` | `timestamp` |  | N | 생성 시각 |
| `processed_at` | `timestamp` |  | Y | 발행 완료 시각 |

동작:

- 신규 블록 인덱싱과 같은 DB 트랜잭션 안에서 INSERT 된다
- `OutboxDispatcher`가 polling 한다
- `jackpotchain.events` exchange로 발행된다

## 관계 요약

```text
wallet 1 --- N auth_refresh_session
wallet 1 --- N wallet_activity
wallet 1 --- N lotto_entry
wallet 1 --- N lotto_ranking
wallet 1 --- N learning_progress
wallet 1 --- N learning_badge
wallet 1 --- N learning_reward
wallet 1 --- 1 learning_report

block 1 --- N transaction
transaction 1 --- N wallet_activity
transaction 1 --- 1 lotto_entry (commit_hash)
transaction 1 --- N lotto_entry (claim_tx_id)
lotto_entry 1 --- 1 lotto_ranking
```

## API -> 저장소 요약

| API | 즉시 PostgreSQL 저장 | 즉시 Redis 저장 | 이후 MQ/sync 기반 DB 반영 |
| --- | --- | --- | --- |
| `POST /v1/auth/challenge` | 없음 | `auth:challenge:*` | 없음 |
| `POST /v1/auth/verify` | `auth_refresh_session` | challenge 갱신/삭제 | 없음 |
| `POST /v1/auth/refresh` | `auth_refresh_session` UPDATE | 없음 | 없음 |
| `POST /v1/auth/logout` | `auth_refresh_session` UPDATE | 없음 | 없음 |
| `POST /v1/wallet` | `wallet` INSERT/UPDATE | 없음 | 없음 |
| `POST /v1/exchange/jack-to-pot` | 없음 | 없음 | API는 즉시 RPC 제출, 이후 block sync 후 `transaction`, `wallet_activity` |
| `POST /v1/lotto/commit` | 없음 | `lotto:idem:*` | API는 즉시 RPC 제출, 이후 block sync 후 `transaction`, `lotto_entry`, `wallet_activity` |
| `POST /v1/lotto/claim` | 요청 시점 직접 저장 없음 | 없음 | API는 즉시 RPC 제출, 이후 block sync 후 `transaction`, `lotto_entry`, `wallet_activity`, `lotto_ranking` |
| `POST /v1/learning/modules/{module}/complete` | `learning_progress`, `learning_reward`, 필요 시 `learning_badge` | 없음 | 없음 |
| `POST /v1/learning/report/generate` | `learning_report`, 필요 시 `learning_reward`, `learning_badge` | 없음 | 없음 |

## 기존 문서 대비 수정 포인트

- Spring HTTP webhook 수신 엔드포인트는 구현되어 있지 않다
- `jackpot_pool` 스키마는 과거 문서와 다르다
- `wallet_activity`는 개념상 모든 활동을 담지만 현재 구현상 적재 범위가 더 좁다
- `learning_*`, `outbox_events` 테이블은 실제 스키마에 존재한다
- 블록/트랜잭션/로또 read model은 원래 쓰기 API가 직접 저장하는 것이 아니라 block sync를 통해 반영된다
