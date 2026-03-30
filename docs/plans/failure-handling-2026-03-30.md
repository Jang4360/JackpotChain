# Fault Handling Implementation Plan

> 작성일: 2026-03-30
> 기준 문서: `docs/reviews/architecture.md`, `BE-ssatto/CLAUDE.md`
> 대상: `BE-ssatto`, `monitoring/`

---

## First Read (구현 전 반드시 읽을 것)

| 파일 | 이유 |
|------|------|
| `BE-ssatto/build.gradle` | Resilience4j 의존성 추가 위치 확인 |
| `BE-ssatto/src/main/java/ssatto/BE_ssatto/global/config/JackpotChainRpcProperties.java` | retry/CB 설정 필드 추가 대상 |
| `BE-ssatto/src/main/java/ssatto/BE_ssatto/domain/blockchain/rpc/JackpotChainHttpRpcClient.java` | invoke() 메서드에 retry + CB + fallback 적용 대상 |
| `BE-ssatto/src/main/java/ssatto/BE_ssatto/global/config/RabbitMQConfig.java` | RetryInterceptor 빈 추가 대상 |
| `BE-ssatto/src/main/java/ssatto/BE_ssatto/domain/blockchain/service/BlockSyncListener.java` | retry 후 DLQ 라우팅 흐름 확인 |
| `BE-ssatto/src/main/java/ssatto/BE_ssatto/domain/lotto/service/LottoService.java` | commit() 멱등키 검사 삽입 위치 |
| `BE-ssatto/src/main/java/ssatto/BE_ssatto/domain/lotto/dto/LottoCommitRequest.java` | idempotencyKey 필드 추가 대상 |
| `BE-ssatto/src/main/resources/application.yml` | resilience4j + idempotency TTL 설정 추가 위치 |
| `BE-ssatto/src/main/resources/db/migration/V1__init_schema.sql` | block/transaction 테이블 컬럼명 확인 (unique constraint 추가용) |
| `monitoring/grafana/provisioning/alerting/rules.yml` | jc-node-connection-critical 제거, CB OPEN 알림으로 교체 |
| `monitoring/grafana/provisioning/dashboards/spring-overview.json` | CB 상태 패널 추가 대상 |

---

## 목표

5가지 장애 처리 메커니즘과 연계 모니터링을 구현한다.

1. **조회성 RPC 재시도**: `getBlockCount`, `getJackpotPool` 등 멱등 조회는 1~2회 재시도
2. **쓰기성 RPC 재시도 금지**: `sendRawTransaction`, `lottocommit` 등 재시도 0회 명시. 멱등키로 중복 보호
3. **Circuit Breaker**: Resilience4j CB — 조회용/쓰기용 분리, half-open 전략 포함
4. **Fallback**: 정보성 조회(`getBlockCount`, `getJackpotPool`)만 stale 캐시 반환. 재무성(`getBalances`, `listUnspent`)은 503
5. **RabbitMQ 멱등성**: `block`/`transaction` 테이블 unique constraint + 재처리 시 예외 catch

---

## 구현 범위

### Step 1 — build.gradle: Resilience4j 의존성 추가

```groovy
implementation 'io.github.resilience4j:resilience4j-spring-boot3:2.2.0'
implementation 'io.github.resilience4j:resilience4j-micrometer:2.2.0'
```

`resilience4j-micrometer`를 포함해야 CB 상태 메트릭이 `/actuator/prometheus`에 자동 노출된다.

---

### Step 2 — JackpotChainRpcProperties: retry/CB 설정 필드 추가

추가 필드:
- `readRetryCount` (기본값 2): 조회성 RPC 재시도 횟수
- `readTimeoutMs` 유지 (5000ms)
- 쓰기성은 재시도 0 — Properties에 별도 필드 없이 코드에서 0 하드코딩

---

### Step 3 — 신규 파일: RpcCircuitBreakerConfig.java

경로: `BE-ssatto/src/main/java/ssatto/BE_ssatto/global/config/RpcCircuitBreakerConfig.java`

**조회용 CB (`rpc-read`)**:
- slidingWindowSize: 10
- failureRateThreshold: 50% (10회 중 5회 실패 시 open)
- slowCallDurationThreshold: 3s
- slowCallRateThreshold: 80%
- waitDurationInOpenState: 30s
- permittedCallsInHalfOpen: 2 (2회 모두 성공 시 close)
- recordExceptions: BusinessException(BLOCKCHAIN_RPC_FAILED), RestClientException

**쓰기용 CB (`rpc-write`)**:
- slidingWindowSize: 5
- failureRateThreshold: 40% (5회 중 2회 실패 시 open)
- waitDurationInOpenState: 60s
- permittedCallsInHalfOpen: 1
- recordExceptions: BusinessException(BLOCKCHAIN_RPC_FAILED), RestClientException

Half-open 프로브 전략:
- 쓰기용 CB half-open 시 실제 사용자 lottocommit이 프로브 역할을 하지 않도록,
  half-open 진입 시 `getBlockCount`(조회)로 health probe 수행.
  프로브 성공 → close, 실패 → open 유지.

---

### Step 4 — JackpotChainHttpRpcClient: retry + CB + fallback 적용

**조회성 메서드**: `getBlockCount`, `getBlockchainInfo`, `getJackpotPool`, `getLottoInfo`, `getBlockHash`, `getBlock`, `listPoolUnspent`

변경 내용:
1. `invokeWithRetry(method, params, retryCount)` 내부 메서드 추가
   - 조회성 → `retryCount = properties.getReadRetryCount()` (기본 2)
   - 재시도 간격: 첫 재시도 즉시, 2차 재시도 500ms 후 (지수 백오프 없이 단순 sleep — 노드 일시 장애 대응)
2. `@CircuitBreaker(name = "rpc-read", fallbackMethod = "fallbackRead")` 적용
3. fallback 메서드 분기:
   - `getBlockCount`, `getJackpotPool`, `getLottoInfo`: Redis `opsForValue().get("rpc:fallback:{method}")` → 값 있으면 반환 + fallback 메트릭 기록, 없으면 `ServiceUnavailableException`
   - `getBalances`, `listUnspent`: fallback 없이 바로 503

**쓰기성 메서드**: `sendRawTransaction`, `grantOnboardingPotReward`

변경 내용:
1. `invokeWrite(method, params)` — 재시도 없음, 단일 호출
2. `@CircuitBreaker(name = "rpc-write")` 적용, fallback 없음 → CB open 시 `ServiceUnavailableException` 반환

**성공 응답 시 Redis에 fallback 값 저장**:
- 조회성 호출 성공 시 `redisTemplate.opsForValue().set("rpc:fallback:{method}", result, 10, MINUTES)`

**fallback 카운터 메트릭**:
```java
meterRegistry.counter("jackpotchain.rpc.fallback", "method", method).increment();
```

---

### Step 5 — LottoCommitRequest: idempotencyKey 추가

```java
public record LottoCommitRequest(
    String fromAddress,
    List<Integer> chosenNumbers,
    String signedTxHex,
    @NotBlank String idempotencyKey   // 추가: 클라이언트가 UUID 생성
) {}
```

---

### Step 6 — LottoService: commit() 멱등키 검사

`commit()` 메서드 진입 시:
1. `redisTemplate.opsForValue().get("lotto:idem:" + idempotencyKey)` 조회
2. 값 있으면 → 기존 txId 반환 (중복 요청 처리)
3. 값 없으면 → `sendRawTransaction` 실행 후 `redisTemplate.opsForValue().set("lotto:idem:" + idempotencyKey, txId, 24, HOURS)`

---

### Step 7 — RabbitMQConfig: 재처리 retry 인터셉터 추가

현재: 메시지 실패 시 즉시 DLQ 라우팅.
변경: `SimpleRabbitListenerContainerFactory`에 `StatefulRetryOperationsInterceptor` 추가.

```
재시도 정책:
- 최대 3회 (1회 원본 + 2회 재시도)
- 재시도 간격: 1s → 3s (지수 백오프, multiplier 3)
- 3회 모두 실패 시 DLQ 라우팅 (기존 동작 유지)
```

`RabbitMQConfig`에 `SimpleRabbitListenerContainerFactory` 빈과 retry interceptor 추가.

---

### Step 8 — Flyway 마이그레이션: unique constraint 추가

신규 파일: `BE-ssatto/src/main/resources/db/migration/V7__add_idempotency_constraints.sql`

```sql
-- 블록 높이 중복 방지 (RabbitMQ 재처리 시 멱등성)
ALTER TABLE block ADD CONSTRAINT uq_block_height UNIQUE (height);

-- 트랜잭션 txId 중복 방지
ALTER TABLE transaction ADD CONSTRAINT uq_transaction_tx_id UNIQUE (tx_id);
```

`BlockchainReadModelSyncService.syncBlock()`에서 unique 제약 위반 예외(`DataIntegrityViolationException`)를 catch해 이미 처리된 블록으로 간주하고 정상 처리.

---

### Step 9 — application.yml: 설정 추가

```yaml
jackpotchain:
  rpc:
    url: ${JACKPOTCHAIN_RPC_URL:http://localhost:8332}
    connect-timeout-ms: 2000
    read-timeout-ms: 5000
    read-retry-count: 2        # 추가

resilience4j:
  circuitbreaker:
    instances:
      rpc-read:
        sliding-window-size: 10
        failure-rate-threshold: 50
        slow-call-duration-threshold: 3s
        slow-call-rate-threshold: 80
        wait-duration-in-open-state: 30s
        permitted-number-of-calls-in-half-open-state: 2
        register-health-indicator: true
      rpc-write:
        sliding-window-size: 5
        failure-rate-threshold: 40
        wait-duration-in-open-state: 60s
        permitted-number-of-calls-in-half-open-state: 1
        register-health-indicator: true

lotto:
  idempotency-ttl-hours: 24    # Redis 멱등키 TTL
```

---

### Step 10 — monitoring/grafana/alerting/rules.yml: 알림 교체

**제거**: `jc-node-connection-critical` (rpc_error rate 기반)
- CB 도입 후 CB open 시 RPC 호출이 차단되어 rpc_error rate가 0으로 떨어짐 → 알림이 꺼지는 역설 발생

**추가 1**: CB OPEN 상태 진입 알림
```yaml
- uid: jc-cb-open-critical
  title: "[CRITICAL] Circuit Breaker OPEN — RPC 차단 중"
  condition: threshold
  for: 0m    # 즉시 발동
  expr: max(resilience4j_circuitbreaker_state{name=~"rpc.*"}) == 1
```

**추가 2**: CB OPEN 지속 (half-open 후에도 복구 안 됨)
```yaml
- uid: jc-cb-open-sustained
  title: "[CRITICAL] Circuit Breaker OPEN 2분 이상 지속"
  condition: threshold
  for: 2m
  expr: max(resilience4j_circuitbreaker_state{name=~"rpc.*"}) == 1
```

**추가 3**: fallback 사용 급증 (정보성, WARN)
```yaml
- uid: jc-fallback-active-warn
  title: "[WARN] RPC Fallback 응답 중"
  condition: threshold
  for: 1m
  expr: sum(rate(jackpotchain_rpc_fallback_total[5m])) > 0
```

---

## 수정 대상 파일

- `BE-ssatto/build.gradle`
- `BE-ssatto/src/main/resources/application.yml`
- `BE-ssatto/src/main/java/ssatto/BE_ssatto/global/config/JackpotChainRpcProperties.java`
- `BE-ssatto/src/main/java/ssatto/BE_ssatto/domain/blockchain/rpc/JackpotChainHttpRpcClient.java`
- `BE-ssatto/src/main/java/ssatto/BE_ssatto/global/config/RabbitMQConfig.java`
- `BE-ssatto/src/main/java/ssatto/BE_ssatto/domain/lotto/dto/LottoCommitRequest.java`
- `BE-ssatto/src/main/java/ssatto/BE_ssatto/domain/lotto/service/LottoService.java`
- `BE-ssatto/src/main/java/ssatto/BE_ssatto/domain/blockchain/service/BlockchainReadModelSyncService.java`
- `monitoring/grafana/provisioning/alerting/rules.yml`

## 새로 만들 파일

- `BE-ssatto/src/main/java/ssatto/BE_ssatto/global/config/RpcCircuitBreakerConfig.java`
- `BE-ssatto/src/main/resources/db/migration/V7__add_idempotency_constraints.sql`

---

## 완료 기준

- 조회성 RPC 실패 시 최대 2회 재시도 후 fallback(캐시) 또는 503 반환
- 쓰기성 RPC는 재시도 없이 단일 호출, 멱등키로 중복 방지
- CB rpc-read: 10회 중 5회 실패 시 open, 30s 후 half-open, 2회 프로브 성공 시 close
- CB rpc-write: 5회 중 2회 실패 시 open, 60s 후 half-open
- RabbitMQ: 메시지 실패 시 최대 3회 재시도 후 DLQ 라우팅
- block/transaction 테이블에 unique constraint 추가, 중복 처리 시 예외 무시
- Grafana: CB OPEN 즉시 Discord 알림 발송, jc-node-connection-critical 제거
- fallback 메트릭 `jackpotchain.rpc.fallback` Prometheus 수집
