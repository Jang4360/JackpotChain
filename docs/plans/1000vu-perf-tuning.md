Read first:
- `docs/records/architecture.md`
- `docs/educates/infra/large_scale.md`
- `BE-ssatto/CLAUDE.md`

Task:
백엔드 1000VU 대응 성능 병목 개선 및 하이브리드 커넥션 제어를 위한 4가지 아키텍처 리팩토링 항목을 상세 스펙에 맞춰 구현한다.

## 1. HikariCP 커넥션 풀 증설 (READ 지연 방지)
- 대상 파일: `src/main/resources/application-prod.yml`, `application-local.yml`
- 상세 구현:
  - `spring.datasource.hikari.maximum-pool-size` 값을 기존 `20`에서 `100`으로 상향한다.
  - 급격한 트래픽 시 커넥션 생성 지연을 막기 위해 `minimum-idle` 역시 `20` 또는 `100`(가능한 경우 최대 풀에 맞춰)으로 증설한다.
  - 이를 통해 1,000명의 동시 유저가 보내는 `GET /v1/lotto/entries`, `GET /v1/learning/overview` 등의 DB READ 요청이 Waiting(Blocking) 없이 즉시 반환(10ms 내외)되도록 보장한다.

## 2. RabbitMQ 비동기 Write-Behind 도입 (WRITE 독점 방지 방파제)
- 기존 문제점: 1000VU 쓰기 요청 발생 시 DB 풀 100개가 모두 락(Lock) 상태에 빠져 조회가 마비됨.
- 변경 대상 DB Write API 명세 (비동기화 대상):
  1. 지갑 온보딩(첫 가입 접속 시): `POST /v1/wallet` 
  2. 튜토리얼 모듈 완료 기록: `POST /v1/learning/modules/{module}/complete`
  3. 튜토리얼 학습 리포트 생성 기록: `POST /v1/learning/report/generate`
  4. 로그인/인증 시 리프레시 세션 적재: `POST /v1/auth/verify`
- 상세 구현:
  - **Publisher 레이어 (Controller)**: 위 4개의 API 컨트롤러는 DB 연결(Transaction)을 아예 열지 않도록 기존 `Service` 로직 호출 부분을 제거한다. 대신, 요청 인자(DTO)를 그대로 래핑하여 `AsyncWritePublisher`를 통해 RabbitMQ Exchange(`ssatto.writes`)로 메시지를 Publish 한 뒤, 즉시 `HTTP 202 Accepted` 응답을 반환하여 톰캣 가상 스레드(Virtual Thread)를 해제한다.
  - **Consumer 레이어 (Service)**: `AsyncWriteConsumer` 컴포넌트를 신설하고, `@RabbitListener(queues = "write.queue", concurrency = "3-5")` 를 설정하여, 100개의 풀 중 스레드 단 3~5개만 사용하여 기존의 `AuthService.verifyChallenge`, `LearningService.completeModule` 등의 DB 트랜잭션 메서드를 순차적으로 호출해 영속화한다.

## 3. 백엔드 블록 동기화 주기 연장 (프론트 폴링 주기 동기화)
- 대상 파일: `ssatto.BE_ssatto.domain.blockchain.scheduler.BlockchainSyncScheduler`
- 상세 구현:
  - 기존 동기화 메서드 `syncToTip()`을 트리거하는 `@Scheduled(fixedDelay = 5000)` 어노테이션에 설정된 5,000ms 주기를 `10000`(10초)으로 변경한다.
  - 프론트엔드의 `usePollingQuery` 기본 간격이 10초로 고정되어 있으므로, 백엔드의 RPC 잦은 호출(5초 주기)로 인한 JackpotChain 노드의 통신 부하를 정합성 손실 없이 절반으로 깎아낸다.

## 4. Redis 캐싱 전면 확대 (Direct RPC Read 방어)
- 주요 수정 빈(`Bean`): `JackpotChainHttpRpcClient` 내부 캐싱 기능
- 보완 설정 파일: `global.config.RedisConfig` (CacheManager에 TTL 시간별 컨피그 등록)
- 상세 구현 대상 API별 캐싱 정책:
  1. 교환 비율 정보 조회 (`GET /v1/exchange/info`):
     - `JackpotChainHttpRpcClient`의 `getExchangeInfo()` 메서드에 `@Cacheable(value = "exchangeInfo")` 어노테이션을 적용한다.
     - `RedisConfig`에 `exchangeInfo` 캐시의 TTL을 `3600초 (1시간)`로 정의하여 노드 통신을 아예 차단한다.
  2. 멤풀 정보 조회 (`GET /v1/blockchain/mempool/transactions`):
     - `JackpotChainHttpRpcClient`의 `getRawMempool()` (또는 `getMempoolTransactionCount()`) 메서드에 `@Cacheable(value = "mempool")`을 적용한다.
     - `RedisConfig`에 `mempool` 캐시의 TTL을 트랜잭션 반영 속도와 최신화 유지 체감 사이의 적정선인 `3초`로 설정하여 부하를 크게 완화한다.
  - **(주의/캐싱 배제) UTXO 및 Claim Context**: `utxos`, `claim-context` 등 트랜잭션 정합성에 직접 개입하는 User-based RPC Read에 대해서는 이중 지불 에러 및 UX 방해 우려가 있으므로 절대 캐시를 타지 않게 기존 상태(No `@Cacheable`)를 유지한다.


Before coding:
1. `global.config.RedisConfig`에 이미 `cacheManager` 등 필요한 TTL 설정 빈 생성 로직이 마련되어 있는지, 없다면 신규 추가가 필요한지 확인한다.
2. 비동기 처리 과정 도입으로 인해 API 리턴 값이 클라이언트(프론트엔드)에서 반환값을 기대하는지(e.g., 새로 생성된 Entity의 ID 등) 파악한다. (리턴 값이 필요하다면 프론트는 Polling으로 확인하거나, HTTP 200 대신 202 응답 후 낙관적 업데이트를 하도록 정책을 협의해야 함)
3. RabbitMQ `ssatto.writes` Exchange 설정에 문제가 없는지 로컬 컨테이너 접속(`http://localhost:15672`)을 통해 미리 점검한다.

After implementation:
docker-compose.local.yml 기반으로 로컬 스택을 구동 및 검증한다.
`docs/result/1000vu-perf-tuning-{date}.md`를 한국어로 작성한다:
- Overview: 어떻게 1000VU 읽기/쓰기 병목을 Hybrid Connection 제어와 Redis 최적화 방어 방식을 통해 격파했는지
- Changed Files: 풀 설정(yml), Queue Producer/Consumer 등록 컨트롤러 상세 구현 변경 점
- Tests Run: 1000명 동시 학습 완료(POST) 및 대시보드 조회(GET) 복합 부하 테스트 시 기존의 500에러 타임아웃 대신 조용하고 유려하게 견뎌내는 로그 결과
- Failed / Unresolved: 동기에서 비동기로 바뀌면서 생기는 프론트엔드의 상태 불일치 등 미해결 프론트 UX 사이드 이펙트
- Next Steps: 프론트엔드 관점의 낙관적 업데이트 대응 또는 WebSocket 등 알림 시스템 계획
