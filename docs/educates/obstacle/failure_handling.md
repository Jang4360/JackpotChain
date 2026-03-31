# JackpotChain 장애 처리 — RPC 복원력, Circuit Breaker, 멱등성

> 작성일: 2026-03-30
> 기준: BE-ssatto/src/main/java/ssatto/BE_ssatto/domain/blockchain/rpc/JackpotChainHttpRpcClient.java,
>       BE-ssatto/src/main/java/ssatto/BE_ssatto/global/config/RpcCircuitBreakerConfig.java,
>       monitoring/grafana/provisioning/alerting/rules.yml

---

## 왜 장애 처리가 필요한가

JackpotChain 서비스는 외부 블록체인 노드(JackpotChain Node)에 JSON-RPC로 의존한다. 노드가 일시적으로 응답하지 못하거나 네트워크가 불안정할 때 Spring Boot가 아무 보호 없이 RPC를 호출하면 세 가지 문제가 생긴다.

첫째, 사용자 요청 스레드가 타임아웃(5초)까지 블로킹된다. 동시 요청이 많으면 전체 스레드 풀이 소진된다.

둘째, 노드가 완전히 죽었는데도 매 요청마다 타임아웃을 기다리는 헛된 시도를 반복한다. 100명이 동시에 접속하면 100번의 5초 대기가 발생한다.

셋째, 쓰기 요청(로또 참여 트랜잭션 제출)을 재시도하면 동일 트랜잭션이 두 번 제출될 수 있다. 블록체인에서 이중 지불은 되돌릴 수 없는 오류다.

이 문제를 해결하기 위해 다섯 가지 메커니즘을 구현했다.

---

## 읽기와 쓰기의 재시도 전략 차이

장애 처리의 핵심 원칙은 "멱등성(idempotency)"이다.

> **멱등성:** 같은 연산을 여러 번 수행해도 결과가 동일한 성질. `getBlockCount()`를 100번 호출해도 블록 높이를 조회할 뿐 상태를 바꾸지 않는다. 반면 `sendRawTransaction()`을 두 번 호출하면 트랜잭션이 두 번 제출된다.

**조회성 RPC (getBlockCount, getJackpotPool 등):** 네트워크 순간 장애로 타임아웃이 나도 재시도가 안전하다. 최대 2회 재시도, 재시도 간격 500ms를 적용했다.

**쓰기성 RPC (sendRawTransaction, grantOnboardingPotReward):** 재시도를 완전히 금지한다. 타임아웃이 났을 때 노드가 트랜잭션을 처리했는지 여부를 알 수 없다. 재시도하면 이중 제출 위험이 있다.

```java
// JackpotChainHttpRpcClient.java

// 조회: CB 감싸기 + 최대 readRetryCount(2)회 재시도
private JsonNode invokeRead(String method, List<Object> params) {
    return cbRead.executeSupplier(() -> invokeWithRetry(method, params));
}

// 쓰기: CB 감싸기만, 재시도 없음
private JsonNode invokeWrite(String method, List<Object> params) {
    return cbWrite.executeSupplier(() -> invoke(method, params));
}

// 재시도 루프 — BLOCKCHAIN_RPC_FAILED(네트워크 오류)만 재시도, 논리 오류는 즉시 전파
private JsonNode invokeWithRetry(String method, List<Object> params) {
    BusinessException lastException = null;
    for (int attempt = 0; attempt <= readRetryCount; attempt++) {
        try {
            if (attempt > 0) Thread.sleep(500L);
            return invoke(method, params);
        } catch (BusinessException e) {
            if (e.getErrorCode() != ErrorCode.BLOCKCHAIN_RPC_FAILED) throw e;
            lastException = e;
        }
    }
    throw lastException;
}
```

**타임아웃이 짧은 이유**는 데이터 최신화와 무관하다. 노드가 죽었다면 기다릴 이유가 없다. 빠른 실패(fail-fast)로 사용자에게 빨리 응답하고 Circuit Breaker가 상태를 감지하도록 신호를 주는 것이 목적이다.

---

## Circuit Breaker — 연속 실패 시 호출 차단

재시도만으로는 충분하지 않다. 노드가 완전히 다운된 상황에서 모든 요청이 `readRetryCount × timeout`만큼 기다린다면 결국 스레드 풀이 소진된다. Circuit Breaker는 이 문제를 해결한다.

> **Circuit Breaker (회로 차단기):** 전기 회로 차단기에서 온 비유. 전류가 과부하되면 차단기가 열려 전류를 막듯, 서비스 실패가 임계치를 넘으면 CB가 열려 이후 요청을 즉시 거절한다.

**세 가지 상태:**

```
CLOSED (정상)
  → 실패율이 임계치를 초과하면 → OPEN

OPEN (차단)
  → 모든 호출을 즉시 거절 (CallNotPermittedException)
  → 대기시간 경과 후 → HALF-OPEN

HALF-OPEN (복구 탐색)
  → 제한적 프로브 요청 허용
  → 프로브 성공 → CLOSED
  → 프로브 실패 → OPEN (대기시간 리셋)
```

조회용과 쓰기용을 분리한 이유는 실패율 기준과 복구 전략이 다르기 때문이다.

```java
// RpcCircuitBreakerConfig.java

// 조회용 CB — 빠른 개방, 빠른 복구
CircuitBreakerConfig readConfig = CircuitBreakerConfig.custom()
    .slidingWindowSize(10)          // 최근 10회 기준
    .failureRateThreshold(50)       // 5회 실패 시 OPEN
    .slowCallDurationThreshold(Duration.ofSeconds(3))
    .slowCallRateThreshold(80)      // 3초 이상 응답이 80% 넘으면 OPEN
    .waitDurationInOpenState(Duration.ofSeconds(30))   // 30초 대기
    .permittedNumberOfCallsInHalfOpenState(2)          // 2회 프로브 성공 시 CLOSE
    .build();

// 쓰기용 CB — 더 민감하게 개방, 더 긴 복구 대기
CircuitBreakerConfig writeConfig = CircuitBreakerConfig.custom()
    .slidingWindowSize(5)
    .failureRateThreshold(40)       // 2회 실패 시 OPEN (더 민감)
    .waitDurationInOpenState(Duration.ofSeconds(60))   // 60초 대기
    .permittedNumberOfCallsInHalfOpenState(1)          // 1회 프로브 (쓰기 테스트는 최소화)
    .build();
```

**Half-open 프로브 전략의 차이:** 조회용 CB의 half-open에서는 실제 들어온 사용자 요청이 프로브 역할을 한다. 쓰기용 CB는 다르다. 실제 `lottocommit` 요청이 half-open 프로브로 실패하면 사용자의 트랜잭션이 손실된다. 쓰기용 CB의 `permittedCallsInHalfOpen=1`이 최소화되어 있는 이유다.

---

## Fallback — stale 캐시 반환 vs 503

CB가 OPEN되거나 재시도가 소진됐을 때 어떻게 응답할지는 API 성격에 따라 다르다.

**stale 반환이 수용 가능한 경우:** `getBlockCount`, `getJackpotPool`, `getLottoInfo`처럼 화면에 정보를 표시하는 용도의 API다. 노드가 잠깐 죽었을 때 "현재 잭팟 ₩12,450 (일시 지연)" 같이 마지막 성공값을 보여주는 것이 에러 페이지보다 UX상 낫다.

**stale 반환이 위험한 경우:** `getBalances`, `listUnspent`는 잔액과 UTXO를 조회한다. 사용자가 이 값을 보고 트랜잭션을 서명해 제출한다. 잘못된 잔액을 보여주면 트랜잭션 실패로 이어진다. 이 경우 fallback 없이 503을 반환한다.

```java
// 정보성 조회 — stale 캐시 반환
@Override
public long getBlockCount() {
    try {
        long count = asRequiredLong(invokeRead("getblockcount", List.of()), "result");
        cacheReadResult("getblockcount", String.valueOf(count));  // 성공 시 캐싱
        return count;
    } catch (CallNotPermittedException | BusinessException e) {
        return Long.parseLong(getFromCacheOrThrow("getblockcount", e));  // stale 반환
    }
}

// 재무성 조회 — fallback 없음, 503 직행
@Override
public JackpotChainBalances getBalances(String address) {
    JsonNode resultNode = invokeRead("getbalances", List.of(address));  // 실패 시 예외 전파
    ...
}
```

fallback이 실제로 사용될 때마다 메트릭을 기록한다:

```java
private String getFromCacheOrThrow(String method, RuntimeException original) {
    String cached = redisTemplate.opsForValue().get(FALLBACK_PREFIX + method);
    if (cached != null) {
        meterRegistry.counter("jackpotchain.rpc.fallback", "method", method).increment();
        return cached;
    }
    throw original;
}
```

---

## 멱등키 — 쓰기성 RPC 중복 제출 방지

### 왜 멱등성이 필요한가

HTTP는 신뢰할 수 없는 전송 계층이다. 다음 시나리오에서 동일 요청이 두 번 도달할 수 있다.

- **네트워크 타임아웃**: FE가 응답을 받지 못하고 재시도 버튼을 누른다.
- **Circuit Breaker 복구 직후**: CB가 OPEN → HALF-OPEN 전환 후 기존 pending 요청과 새 요청이 동시에 들어온다.
- **사용자 실수**: 로또 참여 버튼을 두 번 빠르게 누른다.
- **RabbitMQ At-Least-Once**: 동일 메시지가 Consumer에 두 번 전달된다.

블록체인 트랜잭션은 되돌릴 수 없다. 이중 제출(double-spend)은 사용자 자산에 영향을 주는 회복 불가 오류다. 따라서 **서버가 중복 요청을 검출해 첫 번째 처리 결과를 그대로 반환**하는 멱등성 보장이 필수다.

---

### 프로젝트의 멱등성 구현 지점 전체 정리

| 위치 | 멱등키 | 저장소 | TTL | 중복 시 동작 |
|------|--------|--------|-----|-------------|
| `LottoService.commit()` | `lotto:idem:{idempotencyKey}` (fallback: `signedTxHex` 앞 16자) | Redis | 24시간 | 기존 `txId` 반환, RPC 재호출 없음 |
| `LottoService.claim()` | `lotto:idem:claim:{commitHash}` | Redis | 24시간 | 기존 `claimTxId`로 응답 재구성 반환 |
| `AuthService.verifyChallenge()` | `challengeId` + `used` 플래그 | Redis (AuthChallenge) | `authChallengeTtlSeconds` | 401 또는 challenge not found |
| `BlockchainReadModelSyncService.syncToTip()` | `block.height` DB unique constraint | PostgreSQL | 영구 (constraint) | 예외 catch → warn 로그 후 skip |
| `WalletService.createWallet()` | `wallet.address` DB unique constraint | PostgreSQL | 영구 (constraint) | 기존 지갑 반환 (멱등 생성) |

---

### 1. Lotto commit — Redis 기반 멱등키

**구현 위치**: `LottoService.commit()`

**왜 필요한가**: `sendRawTransaction()`은 블록체인 노드 mempool에 TX를 제출한다. 동일 TX를 두 번 제출하면 노드가 거부하더라도 불필요한 RPC 호출과 오류 로그가 남는다. CB OPEN 상태에서 FE가 재시도하면 문제가 커진다.

```java
// LottoService.java

@Transactional
public String commit(String authenticatedWalletAddress, LottoCommitRequest request) {
    validateWalletSubject(authenticatedWalletAddress, request.fromAddress());
    validateCommitRequest(request);

    // [핵심] idempotencyKey null/blank 방어 — FE가 키를 안 보내도 NPE 없이 동작
    // FE가 idempotencyKey를 전달하면 그 값으로, null이면 signedTxHex 앞 16자를 fallback으로 사용
    String idemKeySuffix = StringUtils.hasText(request.idempotencyKey())
        ? request.idempotencyKey()
        : request.signedTxHex().substring(0, Math.min(16, request.signedTxHex().length()));
    String idemKey = IDEM_PREFIX + idemKeySuffix;  // "lotto:idem:{suffix}"

    String existingTxId = redisTemplate.opsForValue().get(idemKey);
    if (existingTxId != null) {
        // 이미 처리된 요청 → 기존 txId 반환 (RPC 재호출 없음)
        log.info("lotto commit duplicate request detected. idemKeySuffix={}", idemKeySuffix);
        return existingTxId;
    }

    String txId = jackpotChainRpcClient.sendRawTransaction(request.signedTxHex());
    redisTemplate.opsForValue().set(idemKey, txId, IDEM_TTL_HOURS, TimeUnit.HOURS);  // 24시간
    ...
}
```

**Redis 키 구조:**

| 상황 | Redis 키 예시 |
|------|-------------|
| FE가 `idempotencyKey` 전달 | `lotto:idem:3f2a9b1c-...` |
| FE가 `idempotencyKey` 미전달 (fallback) | `lotto:idem:01000000017a3b...` (txHex 앞 16자) |

> **멱등키를 클라이언트가 생성하는 이유**: 서버가 키를 생성하면 재시도 시 새 키가 생성된다. 클라이언트가 같은 키를 들고 재시도해야 "이미 처리됐다"고 판단할 수 있다.  
> **`@Transactional` 추가 이유**: Redis 멱등키 저장은 DB 트랜잭션과 별개지만, 검증 → RPC → Redis 흐름이 단일 처리 단위임을 명시한다. Redis는 트랜잭션에 참여하지 않으므로, RPC 성공 후 Redis 저장 실패 시 멱등키 없이 txId가 소실될 수 있다는 한계는 존재한다(엣지 케이스).

---

### 2. Lotto claim — commitHash 기반 멱등키

**구현 위치**: `LottoService.claim()`

**왜 필요한가**: claim은 `commitHash`당 1회만 가능하다. commit과 달리 FE에서 별도 UUID를 생성할 필요 없이 `commitHash` 자체가 자연스러운 멱등키다. 동일 claim TX를 두 번 제출하면 보상이 이중 지급될 수 있다.

**중복 시 응답 전략**: 단순히 409를 반환하지 않고 **기존 응답을 재구성해 반환**한다. FE 입장에서 재시도는 성공처럼 보여야 한다 — 멱등성의 핵심 원칙이다.

```java
// LottoService.java

public LottoClaimResponse claim(String authenticatedWalletAddress, LottoClaimRequest request) {
    ...
    // claim은 commitHash당 1회만 — commitHash가 자연스러운 멱등키
    String claimIdemKey = IDEM_PREFIX + "claim:" + request.commitHash();
    String existingClaimTxId = redisTemplate.opsForValue().get(claimIdemKey);
    if (existingClaimTxId != null) {
        log.info("lotto claim duplicate request detected. commitHash={}", request.commitHash());
        // 기존 claimTxId로 응답 재구성 (409 반환 ✗, 성공 응답 재구성 ✓)
        LottoEntry entry = lottoEntryRepository.findByCommitTransactionTxId(request.commitHash())
            .orElseThrow(LottoEntryNotFoundException::new);
        Long currentHeight = jackpotChainRpcClient.getBlockCount();
        String status = resolveResultStatus(entry, currentHeight);
        Long rewardJack = resolveRewardJack(status, entry.getMatchCount(), entry.getRewardJack());
        return new LottoClaimResponse(existingClaimTxId, entry.getMatchCount(), rewardJack, LocalDateTime.now());
    }

    ...
    String claimTxId;
    try {
        claimTxId = jackpotChainRpcClient.sendRawTransaction(request.signedTxHex());
    } catch (Exception e) {
        // RPC 실패 시 commitHash 포함 — 로그 검색 시 특정 claim 추적 가능
        log.error("lotto claim rpc failed. commitHash={} fromAddress={}",
            request.commitHash(), request.fromAddress());
        throw e;
    }

    redisTemplate.opsForValue().set(claimIdemKey, claimTxId, IDEM_TTL_HOURS, TimeUnit.HOURS);
    ...
}
```

**commit vs claim 멱등키 비교:**

| | commit | claim |
|--|--------|-------|
| 멱등키 생성자 | FE (UUID) | 서버 (`commitHash` 기반) |
| Redis 키 | `lotto:idem:{idempotencyKey}` | `lotto:idem:claim:{commitHash}` |
| null 대응 | txHex 앞 16자 fallback | 해당 없음 (commitHash는 필수값) |
| 중복 응답 | 기존 `txId` 반환 | 기존 `claimTxId` + 엔트리 재조회 응답 |

---

### 3. Auth Challenge — 단방향 무효화 (used 플래그)

**구현 위치**: `AuthService.verifyChallenge()`

**왜 필요한가**: challenge는 1회용이다. 같은 `challengeId`로 두 번 verify를 시도하면 서명 replay 공격이 가능하다. 이를 방지하기 위해 `used` 플래그로 단방향 무효화한다.

```java
// AuthService.java

AuthChallenge challenge = authChallengeRepository.findById(request.challengeId())
    .orElseThrow(AuthChallengeNotFoundException::new);

// used=true 이거나 TTL 초과 → 즉시 거절
if (challenge.used() || challenge.isExpired(LocalDateTime.now())) {
    authChallengeRepository.delete(request.challengeId());
    throw new AuthChallengeNotFoundException();
}

// 검증 통과 → used=true 마킹 (이후 동일 challengeId로 재사용 불가)
authChallengeRepository.save(challenge.markUsed());
```

이 패턴은 멱등성보다는 **단방향 무효화(one-time use)**에 가깝다. 동일 challenge로 두 번 verify해도 두 번째는 반드시 실패한다.

---

### 4. 블록 동기화 — DB unique constraint 멱등성

**구현 위치**: `BlockchainReadModelSyncService.syncToTip()`

**왜 필요한가**: RabbitMQ At-Least-Once 보장으로 `node.block.created` 이벤트가 두 번 이상 전달될 수 있다. 동일 블록 높이를 두 번 DB에 저장하면 데이터 불일치가 생긴다.

Redis가 아닌 **DB unique constraint**를 최후 방어선으로 사용한다. `check-then-act` 패턴만으로는 Race condition에 취약하다. 두 스레드가 동시에 `findByHeight()` → 없음 → `save()` 시 한쪽이 unique 위반으로 실패한다.

```java
// BlockchainReadModelSyncService.java

for (long height = ...; height <= currentHeight; height++) {
    try {
        syncBlock(height);
    } catch (DataIntegrityViolationException e) {
        // unique constraint 위반 = 이미 동기화된 블록 → 정상 흐름으로 처리
        log.warn("[syncToTip] block already exists, skipping. height={}", height);
    }
}
```

이 방식은 **DB가 최후 보루** 역할을 한다. 애플리케이션 레벨 check를 통과해도 DB constraint가 중복을 차단하고, 예외를 정상 흐름으로 처리해 다음 블록 동기화를 계속한다.

---

### 멱등성 패턴별 선택 기준

| 패턴 | 적합한 상황 | 예시 |
|------|-----------|------|
| **Redis 키 (клиент UUID)** | 클라이언트가 재시도하는 쓰기 요청, 짧은 TTL 허용 | lotto commit |
| **Redis 키 (서버 도메인 ID)** | 도메인 엔티티 ID가 자연 멱등키인 경우 | lotto claim (commitHash) |
| **DB unique constraint** | 영구 보존이 필요하거나 분산 환경에서 Race condition 우려 | block 동기화, wallet 생성 |
| **used 플래그** | 단방향 무효화 — 성공 후 절대 재사용 불가 | auth challenge |

> **공통 원칙**: 멱등성은 "두 번 처리해도 결과가 같다"는 것이지 "두 번째는 에러를 낸다"는 뜻이 아니다. 특히 클라이언트 재시도 시나리오에서는 두 번째 요청도 첫 번째와 동일한 성공 응답을 반환해야 FE가 혼란 없이 동작한다.

---

## RabbitMQ 재처리 시 DB 멱등성

Node가 블록을 채굴하면 `node.block.created` 이벤트가 RabbitMQ를 통해 BE로 전달된다. 네트워크 오류로 메시지 처리가 실패하면 재처리가 발생한다. 동일 블록을 두 번 DB에 저장하려 하면 에러가 생긴다.

**두 가지 방어선을 구축했다.**

첫째, `StatefulRetryOperationsInterceptor`로 메시지 처리 실패 시 최대 3회(1s → 3s 백오프) 재시도 후 DLQ로 라우팅한다.

```java
// RabbitMQConfig.java
@Bean
public RetryOperationsInterceptor blockSyncRetryInterceptor() {
    return RetryInterceptorBuilder.stateless()
        .maxAttempts(3)
        .backOffOptions(1_000L, 3.0, 10_000L)   // 1s, 3s, max 10s
        .recoverer(new RejectAndDontRequeueRecoverer())  // 실패 시 DLQ
        .build();
}
```

둘째, `block.height`와 `transaction.tx_id`에는 V1 마이그레이션부터 unique constraint가 이미 존재한다. 재처리로 동일 블록을 두 번 저장하려 하면 DB가 `DataIntegrityViolationException`을 던진다. 이를 catch해서 "이미 처리된 블록"으로 간주하고 건너뛴다.

```java
// BlockchainReadModelSyncService.syncToTip()
for (long height = ...; height <= currentHeight; height++) {
    try {
        syncBlock(height);
    } catch (DataIntegrityViolationException e) {
        // unique constraint 위반 = 이미 동기화된 블록
        log.warn("[syncToTip] block already exists, skipping. height={}", height);
    }
}
```

> **check-then-act 패턴의 한계:** `findByHeight().orElseGet(() -> save(...))`만으로는 Race condition에 취약하다. 두 스레드가 동시에 조회해 모두 "없다"고 판단하고 동시에 insert를 시도하면 한쪽이 unique 위반으로 실패한다. DB unique constraint를 최후 방어선으로 두고 이 예외를 정상 흐름으로 처리하는 것이 올바른 패턴이다.

---

## 모니터링 — CB 상태 시각화와 알림

Resilience4j는 `resilience4j-micrometer` 의존성만 추가하면 CB 상태를 Prometheus 메트릭으로 자동 노출한다.

```
resilience4j_circuitbreaker_state{name="rpc-read"}   # 0=CLOSED, 1=OPEN, 2=HALF_OPEN
resilience4j_circuitbreaker_calls_total{kind="not_permitted"}  # OPEN 상태에서 차단된 호출 수
jackpotchain_rpc_fallback_total{method="getblockcount"}        # fallback 사용 횟수
```

**기존 `jc-node-connection-critical` 알림을 제거한 이유:**

CB 도입 전에는 `rpc_error` rate > 0.1을 감지했다. CB 도입 후 CB가 OPEN되면 RPC 호출 자체가 차단되어 `rpc_error` rate가 0으로 떨어진다. 알림이 꺼지는 역설이 발생한다. CB가 열려서 시스템이 degraded 상태인데 알림이 없는 상황을 만들었기 때문에 삭제하고 아래 알림으로 교체했다.

| 알림 | 조건 | 발동 기준 |
|------|------|----------|
| CB OPEN 진입 | `resilience4j_circuitbreaker_state == 1` | 즉시 (for: 0m) |
| CB OPEN 2분 지속 | 위 조건 `for: 2m` | half-open 후에도 복구 안 됨 |
| Fallback 사용 중 | `jackpotchain_rpc_fallback_total > 0` | 1분 지속 시 |

---

## 트레이드오프

**CB 도입으로 생긴 복잡성:** CB 상태 자체를 이해해야 장애 원인을 파악할 수 있다. "왜 로또 참여가 안 되지?"라는 질문에 "CB가 OPEN 상태"라는 답을 연결하려면 Grafana 대시보드를 볼 줄 알아야 한다.

**stale 캐시 표시 누락 위험:** `getBlockCount` fallback 응답에 현재 `"stale": true` 플래그가 없다. 사용자가 5분 전 블록 높이를 현재값으로 오인할 수 있다. 응답 DTO에 `stale` 필드와 `asOf` 타임스탬프를 추가하는 것이 다음 개선 과제다.

**멱등키 TTL 24h:** 24시간 이후 같은 키로 재시도하면 중복 제출이 발생한다. 이론상 엣지 케이스지만, 트랜잭션 특성상 24시간 내에 모든 재시도가 완료된다고 가정하고 있다.

---

## 면접 Q&A

**Q. 조회성 RPC는 재시도하면서 쓰기성 RPC는 왜 재시도를 금지하는가?**

조회는 멱등합니다. 몇 번 호출해도 DB나 블록체인 상태를 바꾸지 않습니다. 쓰기는 멱등하지 않습니다. `sendRawTransaction`을 재시도하면 노드가 이미 트랜잭션을 받았는데 네트워크만 끊겼을 때 이중 제출이 됩니다. 멱등키(idempotencyKey)를 클라이언트에서 전달하면 서버가 Redis에서 중복 여부를 확인해 재시도를 안전하게 처리할 수 있습니다.

**Q. Circuit Breaker가 OPEN됐을 때 어떻게 복구되는가?**

Resilience4j의 Half-open 상태가 복구를 담당합니다. `waitDurationInOpenState`(조회 30s, 쓰기 60s) 경과 후 HALF-OPEN으로 전환되고 제한된 프로브 요청을 허용합니다. 프로브가 성공하면 CLOSED로 돌아가고, 실패하면 OPEN으로 되돌아가며 대기시간이 리셋됩니다. 쓰기용 CB는 `permittedCallsInHalfOpen=1`로 설정해 실제 사용자 트랜잭션이 프로브 희생양이 되지 않도록 최소화했습니다.

**Q. 기존 `jc-node-connection-critical` 알림을 왜 제거했는가?**

CB 도입 전에는 RPC 오류율(rpc_error rate)로 노드 장애를 감지했습니다. CB가 OPEN되면 RPC 호출 자체를 차단하기 때문에 rpc_error 카운터가 0으로 떨어집니다. 알림 조건이 충족되지 않아 장애 상태임에도 알림이 꺼지는 역설이 발생합니다. `resilience4j_circuitbreaker_state == 1`을 직접 감지하는 알림으로 교체해 CB OPEN 진입 즉시 Discord 알림이 가도록 수정했습니다.

**Q. RabbitMQ 재처리 시 DB 멱등성을 어떻게 보장하는가?**

두 가지 방어선을 씁니다. 첫 번째는 애플리케이션 레벨에서 `findByHeight()` 조회 후 없을 때만 save하는 패턴입니다. 그런데 이것만으로는 동시에 두 스레드가 같은 블록을 처리하려 할 때 Race condition이 있습니다. 두 번째 방어선은 DB unique constraint입니다. `block.height`와 `transaction.tx_id`에 unique 제약이 있어 중복 insert 시 `DataIntegrityViolationException`이 발생합니다. 이를 catch해서 "이미 처리된 블록"으로 간주하고 건너뜁니다. DB가 최후 보루 역할을 합니다.
