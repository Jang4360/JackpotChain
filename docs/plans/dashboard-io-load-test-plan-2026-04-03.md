# Dashboard I/O Load Test Plan (2026-04-03)

## Read first

- `perf/docs/new_plan.md`
- `perf/docs/performance-improvement-log.md`
- `perf/k6/test_external_io.js`
- `perf/k6/baseline_read.js`
- `monitoring/grafana/provisioning/dashboards/spring-overview.json`
- `BE-ssatto/src/main/java/ssatto/BE_ssatto/domain/blockchain/service/BlockchainQueryService.java`
- `BE-ssatto/src/main/java/ssatto/BE_ssatto/domain/blockchain/rpc/JackpotChainHttpRpcClient.java`
- `BE-ssatto/src/main/java/ssatto/BE_ssatto/global/config/CacheConfig.java`
- `BE-ssatto/src/main/resources/application-dev.yml`
- `docker-compose.dev.yml`

## Goal

- `GET /v1/blockchain/dashboard?limit=1`의 1000 -> 10000 VU 구간 성능을 별도 시나리오로 측정한다.
- DB read 테스트와 섞지 않고, 이 API의 실제 병목이 RPC, Redis cache, JVM executor, node resource 중 어디인지 분리해서 본다.
- 4500 VU 100% 성공률 달성 가능 여부를 "cache on"과 "cache off" 두 모드로 나눠 판단한다.

## Current facts

### Endpoint behavior

- `BlockchainController.getDashboard()`는 `/v1/blockchain/dashboard`를 노출한다.
- `BlockchainQueryService.getDashboard(limit)`는 아래 순서로 동작한다.
  1. `getBlockchainInfo()`
  2. `getPeerInfo()`
  3. `getMempoolTransactionCount()`
  4. `getRecentBlocks(height, limit)`
- `limit=1`이면 캐시 미스 기준 RPC 호출 수는 사실상 5회다.
  - `getblockchaininfo`
  - `getpeerinfo`
  - `getmempoolinfo`
  - `getblockhash`
  - `getblock`

### Existing optimizations

- `getDashboard()`는 `@Cacheable("dashboard")`가 걸려 있다.
- `blockHash` / `block`은 TTL 10분 캐시다.
- `mempool`은 TTL 3초 캐시다.
- RPC client는 Apache HttpClient connection pool `maxTotal=200`, `maxPerRoute=200`을 사용한다.
- RPC duration metric, RPC fallback metric, Resilience4j circuit breaker metric이 이미 있다.

### Important discrepancy in dev

- `docker-compose.dev.yml`은 `SPRING_PROFILES_ACTIVE=dev`로 백엔드를 올린다.
- `application-dev.yml`은 `spring.cache.type: none`이다.
- 즉 현재 dev 성능 테스트는 문서상 설명과 달리 `dashboard` 캐시를 실제로 타지 않을 가능성이 매우 높다.
- 따라서 이번 테스트는 반드시 아래 두 모드로 분리해야 한다.

## Test modes

### Mode A. Raw RPC path

- 목적: cache 없이 순수 RPC fan-out 한계를 본다.
- 설정:
  - `SPRING_PROFILES_ACTIVE=dev`
  - `spring.cache.type=none` 유지
- 의미:
  - node RPC 자체 한계
  - RPC client pool
  - `CompletableFuture.supplyAsync()`의 executor 경쟁
  - circuit breaker / fallback 동작
  를 직접 관찰할 수 있다.

### Mode B. Intended serving path

- 목적: 운영에서 기대하는 "cache 포함 dashboard read path" 한계를 본다.
- 설정 후보:
  - dev 프로필에서 cache 활성화
  - 또는 local/prod와 동일한 cache on 설정으로 별도 컨테이너 실행
- 의미:
  - Redis cache hit 비율
  - cache stampede
  - cache miss 순간의 RPC burst
  - cache on 상태에서 4500 VU / 10000 VU 달성 가능성
  을 본다.

## K6 plan

### Principle

- `baseline_read.js`는 dashboard + lotto 혼합 시나리오이므로 이번 병목 분리에는 부적합하다.
- 이번 API는 `perf/k6/test_external_io.js`를 기준으로 측정하고, 혼합 회귀는 나중에 별도 실행한다.

### Recommended changes to `perf/k6/test_external_io.js`

1. `LIMIT`, `REQUEST_TIMEOUT`, `SLEEP_SECONDS`, `STAGE_PROFILE`, `TEST_TAG`를 env로 받는다.
2. `limit=1`을 기본값으로 유지하되 env로 바꿀 수 있게 만든다.
3. 아래 커스텀 메트릭을 추가한다.
   - `io_success_rate`
   - `io_503_rate`
   - `io_timeout_rate`
   - `io_slow_rate`
4. 응답 status와 timing을 기준으로 실패 유형을 분리한다.
   - `status >= 500`
   - `request timeout`
   - `status == 503`
5. 시나리오는 `ramping-vus`를 유지하되 프로필을 분리한다.
   - smoke: `100 -> 300 -> 500`
   - target: `1000 -> 2000 -> 4000 -> 4500`
   - stretch: `1000 -> 2000 -> 4000 -> 7000 -> 10000`
6. 태그를 붙인다.
   - `api=dashboard_io`
   - `limit=1`
   - `cache_mode=raw|cached`
   - `topology=single|app2`

### If "테스트0 파일"을 꼭 바꿔야 한다면

- `perf/k6/baseline_read.js`는 유지하고, 아래 중 하나만 한다.
  - 선택 1: dashboard 시나리오를 `limit=10`과 `limit=1` 두 개로 분리
  - 선택 2: `baseline_read.js`는 그대로 두고 `baseline_dashboard_io.js`를 새로 만든다
- 권장안은 선택 2다.
- 이유:
  - mixed read baseline과 pure dashboard I/O baseline은 해석 기준이 다르다.
  - 하나의 파일에서 lotto까지 같이 돌리면 DB/Hikari와 RPC 병목이 다시 섞인다.

## Grafana plan

### Keep

- `HTTP Request Throughput`
- `HTTP p95 Latency`
- `HTTP 5xx Error Rate`
- `JVM Thread States`
- `CPU Usage`
- `RPC Duration p95 by Method`
- `RPC Call Rate & Error Rate`

### Replace or add for dashboard I/O test

1. `Dashboard IO Response Rate by Status`
   - filter: `uri="/v1/blockchain/dashboard"` 또는 실제 ingress metric path
   - series: `200`, `503`, `5xx`, `other`
2. `Dashboard IO Success p95`
   - filter: `uri="/v1/blockchain/dashboard", status="200"`
3. `Dashboard IO Throughput`
   - filter: `uri="/v1/blockchain/dashboard"`
4. `RPC Duration p95 by Method (dashboard-only methods)`
   - `getblockchaininfo`
   - `getpeerinfo`
   - `getmempoolinfo`
   - `getblockhash`
   - `getblock`
5. `RPC Call Rate by Method`
   - success / error 분리
6. `RPC Fallback Rate`
   - query: `sum(rate(jackpotchain_rpc_fallback_total[2m])) by (method)`
7. `RPC Circuit Breaker State`
   - query: `max(resilience4j_circuitbreaker_state{name=~"rpc.*"}) by (name)`
8. `JVM Threads Blocked/Waiting`
   - `CompletableFuture` 공용 pool 경합 추적용
9. `Container CPU Usage`
   - spring container
   - blockchain node container
10. `Container Memory Usage`
   - spring container
   - blockchain node container

### Metrics that are currently missing

- Redis cache hit/miss ratio
- dashboard cache hit/miss ratio
- HTTP client pool leased/available/pending
- dedicated executor queue depth

### Recommended instrumentation additions

1. `dashboard.cache.hit`
2. `dashboard.cache.miss`
3. `dashboard.rpc.miss.path.duration`
4. `dashboard.rpc.blocks.duration`
5. `dashboard.executor.active`
6. `dashboard.executor.queue`

## Bottleneck reading guide

### If raw mode fails first

- 주 병목은 DB가 아니라 node RPC fan-out 또는 JVM async execution이다.
- 우선순위:
  1. RPC p95 by method 확인
  2. node container CPU 확인
  3. blocked/waiting thread 확인
  4. circuit breaker / fallback 발생 확인

### If cached mode fails first

- 주 병목은 cache stampede, Redis, 또는 cache miss burst다.
- 우선순위:
  1. cache hit/miss 계측 추가
  2. TTL 3초가 너무 짧은지 확인
  3. miss 동시성 collapse(single-flight) 필요 여부 확인
  4. `dashboard` cache key 단위 request coalescing 검토

### If both modes fail around the same point

- backend scale-out만으로는 부족할 가능성이 높다.
- 이 API는 shared DB보다 shared blockchain node와 shared host compute 영향을 더 크게 받는다.
- 다음 단계는 아래 순서가 맞다.
  1. backend와 node를 같은 EC2에서 분리
  2. backend를 별도 EC2로 scale-out
  3. node RPC 전용 인스턴스 또는 read node 검토

## Mitigation options

### 1. Cache path 강화

- `dashboard` TTL을 3초 -> 5~10초로 늘리는 A/B 테스트
- cache miss 시 동일 key에 대한 동시 요청 합치기
- `getBlockchainInfo`, `getPeerInfo`도 짧은 TTL 캐시 여부 검토

### 2. Executor 분리

- 현재 `CompletableFuture.supplyAsync()`는 공용 pool을 쓴다.
- dashboard 전용 executor를 명시적으로 분리하고 계측한다.
- node RPC I/O 대기를 common pool에 섞어 두는 것은 고부하에서 해석이 어렵다.

### 3. Node/RPC capacity 분리

- 이 API는 DB replica보다 node RPC capacity가 더 직접적인 개선 포인트다.
- DB replica는 이 endpoint 단독 기준 1차 대책이 아니다.

### 4. Topology change

- 같은 EC2 내 컨테이너 수평 확장은 ceiling을 늦출 뿐이다.
- 4500 -> 10000 목표면 결국 EC2 분리 수평 확장을 봐야 한다.
- 최소한 backend host와 blockchain node host는 분리하는 편이 낫다.

## Execution order

1. dev 환경에서 cache on/off 실제 상태를 먼저 확인
2. `test_external_io.js`를 env-parameterized script로 정리
3. Grafana dashboard에 dashboard I/O 전용 panel 추가
4. raw mode smoke (`100 -> 500`)
5. raw mode target (`1000 -> 4500`)
6. cached mode smoke (`100 -> 500`)
7. cached mode target (`1000 -> 4500`)
8. 둘 다 통과하면 stretch (`7000 -> 10000`)

## Success criteria

- target test에서 `4500 VU` 100% success
- `status 200` 기준 p95가 명확히 유지
- raw mode와 cached mode의 ceiling 차이가 숫자로 설명 가능
- Grafana에서 실패 원인이 아래 중 하나로 단정 가능
  - node RPC saturation
  - cache miss burst
  - executor/thread contention
  - backend host CPU saturation

## Explicit non-goal

- 이번 endpoint에 대해 DB read 실험의 Hikari tuning 논리를 그대로 적용하지 않는다.
- DB replica를 먼저 붙이는 것은 우선순위가 아니다.
