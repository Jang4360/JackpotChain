# 로또 Commit/Claim TX — HTTP RPC → Transactional Outbox + RabbitMQ 전환

> 작성일: 2026-03-31
> 대상: `BE-ssatto`
> 기준: `LottoService.java`, `OutboxEvent.java`, `OutboxDispatcher.java`, `RabbitMQConfig.java`, `docs/educates/infra/rabbitmq.md`, `docs/records/architecture.md`

---

## Read first

이 작업을 시작하기 전에 아래 파일을 순서대로 읽는다.

```
Read first:
- docs/records/architecture.md              ← 전체 시스템 구성, RPC 경로 파악
- docs/educates/infra/rabbitmq.md           ← Outbox 패턴, DLQ, At-Least-Once 설명
- BE-ssatto/CLAUDE.md                        ← 서비스 레이어 규칙, 로깅 정책
- docs/records/api.md                        ← commit/claim API 계약, 응답 코드
- docs/reviews/monitoring.md                 ← 로깅·메트릭 기준 (INFO/WARN/ERROR)
```

---

## Goal

로또 commit/claim TX 제출은 현재 **HTTP RPC 직접 호출**로 처리된다.

```
현재 (HTTP RPC 직접 호출):

FE → POST /lotto/commit → LottoService.commit()
                              │
                              ▼
                   jackpotChainRpcClient.sendRawTransaction()
                              │ (동기 HTTP, blockchain node 직접 연결)
                              ▼
                       blockchain node mempool
```

**문제**: blockchain node 장애 또는 BE 배포 중 restart 시 TX 제출 자체가 실패한다. 서버 장애가 사용자 트랜잭션에 직접 전파된다.

---

## 설계 목표

```
목표 (Transactional Outbox + RabbitMQ Consumer):

FE → POST /lotto/commit → LottoService.commit()
                              │  @Transactional
                              ├─ LottoEntry DB 저장
                              └─ OutboxEvent(lotto.commit.submitted) DB 저장
                                    ↑
                              같은 트랜잭션 → 원자성 보장

OutboxDispatcher (1초 polling)
    │  PENDING 이벤트 조회
    ▼
RabbitMQ Exchange (jackpotchain.events)
    │  routing_key: lotto.commit.submitted
    ▼
lotto.commit.queue
    │
    ▼
LottoCommitConsumer.handleCommit()
    │  sendRawTransaction() → blockchain node HTTP RPC
    ▼
blockchain node mempool
```

**효과**:
- BE 배포 중 restart → Outbox에 이벤트가 남아 있으므로 재기동 후 재처리
- blockchain node 장애 → Consumer가 DLQ로 격리, 복구 후 수동 재투입 가능
- 서버 장애 전파 차단 (Fault Isolation)

---

## 기존 Outbox 인프라 현황

이미 구현된 Outbox 구조:

| 컴포넌트 | 파일 | 현재 용도 |
|---------|------|----------|
| `OutboxEvent` 엔티티 | `domain/outbox/entity/OutboxEvent.java` | `block.synced` 이벤트 저장 |
| `OutboxDispatcher` | `domain/outbox/service/OutboxDispatcher.java` | 1초 주기 PENDING → RabbitMQ 발행 |
| `OutboxEventRepository` | `domain/outbox/repository/OutboxEventRepository.java` | PENDING 조회 |
| `RabbitMQConfig` | `global/config/RabbitMQConfig.java` | Exchange, Queue, DLQ, RetryInterceptor 설정 |

**이번 작업은 기존 Outbox 인프라를 그대로 활용** — 새 Queue/Routing Key 추가와 `OutboxEvent` 팩토리 메서드 추가만 필요.

---

## Scope

- `BE-ssatto` 레이어만 수정
- FE, blockchain node, Nginx 변경 없음
- DB 스키마 변경 없음 (`outbox_events` 테이블 재사용)
- `LottoService.commit()` / `LottoService.claim()` 내부 변경

---

## Failure Points

| 실패 지점 | 현재 동작 | 목표 동작 |
|----------|----------|----------|
| blockchain node RPC 장애 | commit/claim API 503 실패 | Outbox → Consumer → DLQ 격리, 복구 후 재처리 |
| BE 배포 중 restart | TX 제출 중 요청 유실 | Outbox 커밋 후 재기동 시 재처리 |
| BE DB 저장 + RabbitMQ 발행 불일치 | (현재 해당 없음) | Outbox 트랜잭션으로 원자성 보장 |
| Consumer 처리 실패 | (현재 해당 없음) | 3회 재시도 후 DLQ 격리 (기존 RetryInterceptor 활용) |
| 같은 메시지 2회 전달 (At-Least-Once) | (현재 해당 없음) | Consumer 멱등성 → `commitHash`/`signedTxHex`로 중복 RPC 방지 |

---

## Impacted Layers

| 레이어 | 파일 | 변경 성격 |
|--------|------|----------|
| Config | `RabbitMQConfig.java` | `lotto.commit.queue`, `lotto.claim.queue`, DLQ, Binding 추가 |
| Entity | `OutboxEvent.java` | `lottoCommitSubmitted()`, `lottoClaimSubmitted()` 팩토리 메서드 추가 |
| Service | `LottoService.java` | `commit()`: RPC 직접 호출 → Outbox 저장으로 전환. `claim()`: 동일. |
| Consumer | `LottoCommitConsumer.java` (신규) | `lotto.commit.queue` 구독, RPC 제출 |
| Consumer | `LottoClaimConsumer.java` (신규) | `lotto.claim.queue` 구독, RPC 제출 |

---

## Implementation Steps

### Step 1 — `RabbitMQConfig.java` — Queue/Binding 추가

```java
// Routing Keys
public static final String ROUTING_LOTTO_COMMIT = "lotto.commit.submitted";
public static final String ROUTING_LOTTO_CLAIM  = "lotto.claim.submitted";

// Queue Names
public static final String QUEUE_LOTTO_COMMIT      = "lotto.commit.queue";
public static final String QUEUE_LOTTO_COMMIT_DLQ  = "lotto.commit.queue.dlq";
public static final String QUEUE_LOTTO_CLAIM       = "lotto.claim.queue";
public static final String QUEUE_LOTTO_CLAIM_DLQ   = "lotto.claim.queue.dlq";

// Queue Beans
@Bean
public Queue lottoCommitQueue() {
    return QueueBuilder.durable(QUEUE_LOTTO_COMMIT)
        .withArguments(Map.of(
            "x-dead-letter-exchange",    "",
            "x-dead-letter-routing-key", QUEUE_LOTTO_COMMIT_DLQ
        ))
        .build();
}

@Bean
public Queue lottoCommitDlq() {
    return QueueBuilder.durable(QUEUE_LOTTO_COMMIT_DLQ).build();
}

@Bean
public Queue lottoClaimQueue() {
    return QueueBuilder.durable(QUEUE_LOTTO_CLAIM)
        .withArguments(Map.of(
            "x-dead-letter-exchange",    "",
            "x-dead-letter-routing-key", QUEUE_LOTTO_CLAIM_DLQ
        ))
        .build();
}

@Bean
public Queue lottoClaimDlq() {
    return QueueBuilder.durable(QUEUE_LOTTO_CLAIM_DLQ).build();
}

// Binding Beans
@Bean
public Binding lottoCommitBinding(...) { ... }

@Bean
public Binding lottoClaimBinding(...) { ... }

// Consumer Container Factory (RetryInterceptor 재사용 또는 별도 생성)
@Bean
public SimpleRabbitListenerContainerFactory lottoRpcContainerFactory(...) { ... }
```

> **RetryInterceptor**: 기존 `blockSyncRetryInterceptor`(3회, 지수 백오프 1s→3s)를 재사용하거나 `lottoRpcRetryInterceptor`를 별도 생성한다.  
> **Consumer Factory 분리 이유**: 블록 동기화와 로또 TX 처리는 실패 전파 방식이 달라야 할 수 있음 (예: 로또는 더 공격적인 재시도 필요 시).

---

### Step 2 — `OutboxEvent.java` — 팩토리 메서드 추가

```java
/**
 * 로또 커밋 TX 제출 이벤트를 생성한다.
 *
 * [캐시 정책 주의]
 * commit 직후 lotto-overview 캐시를 evict하지 않는다.
 * TX가 mempool에 있는 동안 RPC 재조회해도 잔액이 바뀌지 않으므로 evict 실효 없음.
 * 블록 확정 후 BlockSyncListener가 wallet-balance 캐시를 evict한다.
 *
 * @param fromAddress  제출 지갑 주소
 * @param signedTxHex  서명된 TX hex
 * @param idempotencyKey 중복 요청 방지 키
 */
public static OutboxEvent lottoCommitSubmitted(
    String fromAddress, String signedTxHex, String idempotencyKey
) {
    String payload = String.format(
        "{\"fromAddress\":\"%s\",\"signedTxHex\":\"%s\",\"idempotencyKey\":\"%s\"}",
        fromAddress, signedTxHex, idempotencyKey
    );
    return new OutboxEvent("lotto.commit.submitted", "lotto.commit.submitted", payload);
}

/**
 * 로또 클레임 TX 제출 이벤트를 생성한다.
 */
public static OutboxEvent lottoClaimSubmitted(
    String fromAddress, String commitHash, String signedTxHex
) {
    String payload = String.format(
        "{\"fromAddress\":\"%s\",\"commitHash\":\"%s\",\"signedTxHex\":\"%s\"}",
        fromAddress, commitHash, signedTxHex
    );
    return new OutboxEvent("lotto.claim.submitted", "lotto.claim.submitted", payload);
}
```

> Jackson serialization 사용 중이면 ObjectMapper 활용으로 리팩토링 가능. 일단 String.format으로 단순 구현.

---

### Step 3 — `LottoService.commit()` — RPC → Outbox 전환

**Before** (현재):
```java
@Transactional  // 이 어노테이션이 없거나, OutboxEvent 저장 없음
public String commit(String authenticatedWalletAddress, LottoCommitRequest request) {
    // ... 검증 ...
    String txId = jackpotChainRpcClient.sendRawTransaction(request.signedTxHex()); // 직접 RPC
    redisTemplate.opsForValue().set(idemKey, txId, IDEM_TTL_HOURS, TimeUnit.HOURS);
    BusinessEventLogger.info(LOTTO_COMMIT_SUBMITTED, ...);
    return txId;
}
```

**After** (Outbox 전환):
```java
@Transactional  // OutboxEvent 저장과 원자적 처리
public String commit(String authenticatedWalletAddress, LottoCommitRequest request) {
    validateWalletSubject(authenticatedWalletAddress, request.fromAddress());
    validateCommitRequest(request);

    // 멱등키 중복 확인 (기존 유지)
    String idemKey = IDEM_PREFIX + request.idempotencyKey();
    String existingTxId = redisTemplate.opsForValue().get(idemKey);
    if (existingTxId != null) {
        log.info("lotto commit duplicate request detected. idempotencyKey={}", request.idempotencyKey());
        return existingTxId;
    }

    // [변경] RPC 직접 호출 → Outbox 저장
    outboxEventRepository.save(
        OutboxEvent.lottoCommitSubmitted(
            request.fromAddress(),
            request.signedTxHex(),
            request.idempotencyKey()
        )
    );

    BusinessEventLogger.info(
        LoggingEventType.LOTTO_COMMIT_SUBMITTED,
        "lotto commit enqueued to outbox",
        LoggingUtils.fields(
            LoggingFields.WALLET_ADDRESS, request.fromAddress()
        )
    );

    // [변경] txId는 Consumer 처리 후 알 수 있으므로 commitHash 대신 임시 outboxId 반환
    // 또는 FE가 비동기 처리를 인지하고 entries polling으로 상태 확인
    return "pending"; // 아래 '응답 설계' 섹션 참고
}
```

> **⚠️ 응답 설계 결정 필요**: 현재 `POST /lotto/commit`은 `commitHash`를 즉시 반환한다. Outbox 비동기 전환 시 `commitHash`(=txId)는 Consumer가 RPC를 완료한 후에만 알 수 있다.
>
> **선택지 A**: `{ "status": "PENDING", "outboxId": "uuid" }` 반환 → FE가 `GET /lotto/entries` polling으로 상태 확인 (`api.md` Polling 전략에 이미 정의됨)  
> **선택지 B**: 서버가 FE로부터 받은 `signedTxHex`에서 txId를 직접 디코딩해 즉시 반환 (blockchain 라이브러리 의존)  
> **선택지 C**: Outbox ID를 임시 식별자로 반환하고 LottoEntry에 매핑
>
> **권장: 선택지 A** — `api.md` 기존 Polling 전략과 일치. FE는 이미 commit 후 entries polling을 설계로 가정하고 있다 (`docs/reviews/fe-be-api.md` §5 참고).

---

### Step 4 — `LottoService.claim()` — RPC → Outbox 전환

```java
@Transactional
public LottoClaimResponse claim(String authenticatedWalletAddress, LottoClaimRequest request) {
    validateWalletSubject(authenticatedWalletAddress, request.fromAddress());
    validateAddress(request.fromAddress());
    blockchainReadModelSyncService.syncToTip(); // 최신 상태 확인 (RPC, 유지)

    // ... 엔트리 조회 및 클레임 가능 여부 검증 ...

    // [변경] RPC 직접 호출 → Outbox 저장
    outboxEventRepository.save(
        OutboxEvent.lottoClaimSubmitted(
            request.fromAddress(),
            request.commitHash(),
            request.signedTxHex()
        )
    );

    BusinessEventLogger.info(
        LoggingEventType.LOTTO_CLAIM_SUBMITTED,
        "lotto claim enqueued to outbox",
        LoggingUtils.fields(
            LoggingFields.TX_ID, request.commitHash(),
            LoggingFields.WALLET_ADDRESS, request.fromAddress()
        )
    );

    return new LottoClaimResponse("pending", ...); // 동일한 응답 설계 결정 필요
}
```

---

### Step 5 — `LottoCommitConsumer.java` 신규 구현

```java
/**
 * lotto.commit.queue 구독 Consumer.
 *
 * <p>At-Least-Once 전달 보장으로 인해 동일 메시지가 중복 전달될 수 있다.
 * Redis 멱등키(IDEM_PREFIX + idempotencyKey)로 중복 RPC 제출을 방지한다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LottoCommitConsumer {

    private static final String IDEM_PREFIX = "lotto:idem:";
    private static final long IDEM_TTL_HOURS = 24L;

    private final JackpotChainRpcClient jackpotChainRpcClient;
    private final StringRedisTemplate redisTemplate;

    @RabbitListener(
        queues = RabbitMQConfig.QUEUE_LOTTO_COMMIT,
        containerFactory = "lottoRpcContainerFactory"
    )
    public void handleCommit(Message message) {
        String payload = new String(message.getBody(), StandardCharsets.UTF_8);
        // payload 파싱 (JSON → LottoCommitPayload)
        LottoCommitPayload event = parsePayload(payload);

        // 멱등성 검사 — 동일 idempotencyKey RPC 중복 방지
        String idemKey = IDEM_PREFIX + event.idempotencyKey();
        if (redisTemplate.opsForValue().get(idemKey) != null) {
            log.info("[LottoCommitConsumer] 중복 메시지 감지, RPC 스킵. idempotencyKey={}",
                event.idempotencyKey());
            return; // ack 처리 (메시지 폐기)
        }

        String txId = jackpotChainRpcClient.sendRawTransaction(event.signedTxHex());
        redisTemplate.opsForValue().set(idemKey, txId, IDEM_TTL_HOURS, TimeUnit.HOURS);

        BusinessEventLogger.info(
            LoggingEventType.LOTTO_COMMIT_SUBMITTED,
            "lotto commit submitted via rabbitmq consumer",
            LoggingUtils.fields(
                LoggingFields.TX_ID, txId,
                LoggingFields.WALLET_ADDRESS, event.fromAddress()
            )
        );
    }
}
```

---

### Step 6 — `LottoClaimConsumer.java` 신규 구현

```java
/**
 * lotto.claim.queue 구독 Consumer.
 *
 * <p>commitHash를 멱등 키로 사용해 중복 RPC 방지.
 * 동일 commitHash에 대해 claim TX는 1회만 제출된다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LottoClaimConsumer {

    private static final String IDEM_PREFIX = "lotto:idem:claim:";
    private static final long IDEM_TTL_HOURS = 24L;

    private final JackpotChainRpcClient jackpotChainRpcClient;
    private final StringRedisTemplate redisTemplate;

    @RabbitListener(
        queues = RabbitMQConfig.QUEUE_LOTTO_CLAIM,
        containerFactory = "lottoRpcContainerFactory"
    )
    public void handleClaim(Message message) {
        String payload = new String(message.getBody(), StandardCharsets.UTF_8);
        LottoClaimPayload event = parsePayload(payload);

        // 멱등성 검사 — commitHash 기준 1회만 RPC 제출
        String idemKey = IDEM_PREFIX + event.commitHash();
        if (redisTemplate.opsForValue().get(idemKey) != null) {
            log.info("[LottoClaimConsumer] 중복 메시지 감지, RPC 스킵. commitHash={}",
                event.commitHash());
            return;
        }

        String claimTxId = jackpotChainRpcClient.sendRawTransaction(event.signedTxHex());
        redisTemplate.opsForValue().set(idemKey, claimTxId, IDEM_TTL_HOURS, TimeUnit.HOURS);

        BusinessEventLogger.info(
            LoggingEventType.LOTTO_CLAIM_SUBMITTED,
            "lotto claim submitted via rabbitmq consumer",
            LoggingUtils.fields(
                LoggingFields.TX_ID, claimTxId,
                LoggingFields.WALLET_ADDRESS, event.fromAddress()
            )
        );
    }
}
```

---

### Step 7 — LottoEntry 연동 (옵션)

Consumer가 RPC 완료 후 `LottoEntry`의 `commitTxId` 또는 `claimTxId`를 업데이트하면 FE가 polling 시 실제 txId를 확인할 수 있다. 이 업데이트도 Consumer 내부에서 처리.

```java
// LottoCommitConsumer.handleCommit() 내부 추가
lottoEntryRepository.updateCommitTxId(event.fromAddress(), txId);
// 또는 LottoEntry 신규 생성 포함 (현재 commit() 내부에서 저장 중인지 확인 필요)
```

---

## ADR 추가 필요

> 이 변경은 이벤트 구동 아키텍처로의 전환이므로 ADR 작성이 필요하다.
>
> **`docs/adrs/ADR-006-lotto-commit-claim-outbox.md`** 작성:
> - 결정: HTTP RPC 직접 호출 → Transactional Outbox + RabbitMQ Consumer
> - 이유: 서버/노드 장애 전파 차단, At-Least-Once 보장
> - 감수한 트레이드오프: API 응답이 비동기화됨, FE polling 설계 필요
> - 재검토 조건: commit/claim 응답 실시간성 요구가 높아지면 Saga 패턴 검토

---

## Test Checklist

### 단위 테스트

| 케이스 | 검증 |
|-------|------|
| `commit()` 정상 — Outbox 저장 | `outboxEventRepository.save` 호출, RPC `sendRawTransaction` **없음** |
| `commit()` 멱등키 존재 — 중복 방지 | Outbox 저장 없음, 기존 txId 반환 |
| `LottoCommitConsumer.handleCommit()` 정상 | `sendRawTransaction` 호출, 멱등키 Redis 저장 |
| `LottoCommitConsumer.handleCommit()` 중복 메시지 | `sendRawTransaction` 없음 (멱등성) |
| `LottoCommitConsumer.handleCommit()` RPC 장애 | 예외 전파 → Consumer retry → DLQ |
| `claim()` 정상 — Outbox 저장 | Outbox 저장, RPC 없음 |
| `LottoClaimConsumer.handleClaim()` 중복 commitHash | `sendRawTransaction` 없음 |

### 통합 검증 (로컬 Docker Compose 실행)

```bash
docker compose --env-file .env.local -f docker-compose.local.yml up -d
```

**시나리오 1 — commit Outbox 정상 흐름**
1. `POST /api/v1/lotto/commit` → 200, `{ "status": "PENDING" }` 수신
2. DB `outbox_events` → status=PENDING, eventType=lotto.commit.submitted 레코드 존재 확인
3. 1~2초 후 OutboxDispatcher 발행 → DB status=PROCESSED 전환 확인
4. RabbitMQ Management UI (localhost:15672) → `lotto.commit.queue` 메시지 소비 확인
5. Consumer 처리 → Redis `lotto:idem:{key}` 저장 확인
6. BE 로그에 `lotto commit submitted via rabbitmq consumer` 출력 확인

**시나리오 2 — blockchain node 장애 시 격리**
1. blockchain node 컨테이너 일시 중지: `docker stop jc-node`
2. `POST /api/v1/lotto/commit` → 200 (Outbox 저장 성공)
3. Consumer 처리 실패 → 3회 재시도 → `lotto.commit.queue.dlq`로 격리
4. RabbitMQ UI → `lotto.commit.queue.dlq`에 메시지 존재 확인
5. node 복구: `docker start jc-node`
6. DLQ 메시지 수동 재투입 → Consumer 정상 처리 확인

**시나리오 3 — BE restart 시 이벤트 보존**
1. `POST /api/v1/lotto/commit` → 200
2. OutboxDispatcher 발행 직전에 BE 재시작: `docker restart jc-backend`
3. 재기동 후 DB `outbox_events` status=PENDING 유지 확인
4. OutboxDispatcher 재기동 후 PENDING 이벤트 재발행 → 정상 처리 확인

**시나리오 4 — Consumer 멱등성 (중복 메시지)**
1. Consumer를 일시 정지한 상태에서 동일 payload를 `lotto.commit.queue`에 2회 직접 publish
2. Consumer 재시작 → 첫 번째 처리 + RPC 호출, 두 번째 처리 → 멱등 스킵 확인
3. `sendRawTransaction` RPC 1회만 호출 확인

**시나리오 5 — claim Outbox 정상 흐름**
1. WINNING 엔트리 준비 후 `POST /api/v1/lotto/claim` → 200
2. DB, RabbitMQ, Consumer 흐름 시나리오 1과 동일하게 확인

---

## Observability Checklist

- [ ] `POST /lotto/commit` 수신 시 `lotto commit enqueued to outbox` INFO 로그
- [ ] `POST /lotto/claim` 수신 시 `lotto claim enqueued to outbox` INFO 로그
- [ ] Consumer 처리 성공 시 `lotto commit submitted via rabbitmq consumer` INFO 로그 (txId 포함)
- [ ] Consumer 처리 실패 시 ERROR 로그 (commitHash/idempotencyKey 포함)
- [ ] DLQ 메시지 격리 시 WARN 로그
- [ ] RabbitMQ Management UI — `lotto.commit.queue`, `lotto.claim.queue` 모니터링

---

## Done Criteria

- [ ] `RabbitMQConfig.java` — `lotto.commit.queue`, `lotto.claim.queue` + DLQ + Binding + ContainerFactory 추가
- [ ] `OutboxEvent.java` — `lottoCommitSubmitted()`, `lottoClaimSubmitted()` 팩토리 메서드 추가
- [ ] `LottoService.commit()` — RPC 직접 호출 제거, Outbox 저장으로 전환, `@Transactional` 추가
- [ ] `LottoService.claim()` — 동일
- [ ] `LottoCommitConsumer.java` 신규 구현 (멱등성 포함)
- [ ] `LottoClaimConsumer.java` 신규 구현 (멱등성 포함)
- [ ] `docs/adrs/ADR-006-lotto-commit-claim-outbox.md` 작성
- [ ] 단위 테스트 7케이스 작성 및 통과
- [ ] `docker-compose.local.yml` 기반 시나리오 1~5 PASS
- [ ] `docs/result/lotto-commit-claim-outbox-2026-03-31.md` 한국어 결과 문서 작성

---

## After implementation

`docker-compose.local.yml`을 실행해서 테스트 검증한다:

```bash
docker compose --env-file .env.local -f docker-compose.local.yml up -d
```

검증 시나리오:
- commit/claim Outbox 정상 흐름: DB → OutboxDispatcher → RabbitMQ → Consumer → blockchain node
- blockchain node 장애 시 DLQ 격리 및 복구 후 재처리
- BE restart 시 PENDING 이벤트 보존 및 재처리
- Consumer 멱등성: 동일 메시지 2회 전달 시 RPC 1회만 호출
- RabbitMQ Management UI (localhost:15672)에서 Queue 상태 확인

`docs/result/lotto-commit-claim-outbox-2026-03-31.md`를 한국어로 작성한다:
- Overview: HTTP RPC → Outbox + RabbitMQ 전환 이유와 결과
- Changed Files: 변경 파일 목록과 이유
- Tests Run: 시나리오별 Before/After, DLQ 격리 확인
- Failed / Unresolved: FE API 응답 비동기화에 따른 UI 대응 방안
- Next Steps: ADR-006 작성, Consumer 스케일아웃 시 순서 보장 고려
