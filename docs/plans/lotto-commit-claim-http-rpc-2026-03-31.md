# 로또 Commit/Claim HTTP RPC 흐름 개선

> 작성일: 2026-03-31
> 대상: `BE-ssatto`
> 기준: `LottoService.java`, `JackpotChainHttpRpcClient.java`, `docs/records/api.md`, `docs/reviews/fe-be-api.md`, `docs/records/architecture.md`

---

## Read first

이 작업을 시작하기 전에 아래 파일을 순서대로 읽는다.

```
Read first:
- docs/records/architecture.md       ← 전체 시스템 구성, RPC 경로 파악
- docs/records/api.md                ← commit/claim API 계약, 응답 코드
- docs/reviews/fe-be-api.md          ← FE polling 전략, POST 후 refetch 패턴
- BE-ssatto/CLAUDE.md                ← 서비스 레이어 규칙, 로깅 정책
- docs/reviews/monitoring.md         ← 로깅·메트릭 기준 (INFO/WARN/ERROR)
```

---

## Goal

로또 commit/claim은 **RabbitMQ가 아닌 HTTP RPC**로 처리된다.

```
FE (signed TX 생성)
    │ POST /v1/lotto/commit
    ▼
LottoService.commit()
    │ jackpotChainRpcClient.sendRawTransaction(signedTxHex)
    ▼
blockchain node (mempool)
    │ 블록 채굴 후 확정
    ▼
RabbitMQ node.block.created → BlockSyncListener → syncToTip (Read Model 동기화)
```

현재 구현 상태를 검토하면:

| 항목 | commit | claim |
|------|--------|-------|
| HTTP RPC 제출 (`sendRawTransaction`) | ✅ 구현 | ✅ 구현 |
| 멱등키 중복 방지 (Redis `IDEM_PREFIX`) | ✅ 구현 | ❌ 미구현 |
| Circuit Breaker (CB Write) | ✅ RpcClient 레벨 | ✅ RpcClient 레벨 |
| 구조화 로그 (`LOTTO_COMMIT_SUBMITTED`) | ✅ 구현 | ✅ 구현 (`LOTTO_CLAIM_SUBMITTED`) |
| `lotto-overview` 캐시 evict | ❌ 미적용 (mempool 대기라 실효 없음 — 의도된 설계) | ❌ 미적용 (동일) |

**이번 작업 목표:**
1. `claim`에 멱등키 중복 방지 추가 (`commit`과 동일 패턴)
2. HTTP RPC 경로 흐름을 아키텍처 문서 및 observability 관점에서 명문화
3. `LottoCommitRequest` DTO의 `idempotencyKey` 필드 존재 여부 확인 및 `LottoClaimRequest`에 동일 패턴 추가

---

## Scope

- `BE-ssatto` 레이어만 수정
- FE, blockchain, Nginx 코드 변경 없음
- DB 스키마 변경 없음
- RabbitMQ / 블록 동기화 로직 변경 없음

---

## 아키텍처 확인 — HTTP RPC vs. RabbitMQ 역할 분리

| 경로 | 역할 |
|------|------|
| `POST /lotto/commit` → HTTP RPC | TX를 blockchain mempool에 즉시 제출 |
| `POST /lotto/claim` → HTTP RPC | 보상 클레임 TX를 blockchain mempool에 즉시 제출 |
| RabbitMQ `node.block.created` → `BlockSyncListener` | 블록 확정 후 Read Model(DB) 동기화 |

**핵심 분리 원칙:**
- Write path (TX 제출) = HTTP RPC, 동기(synchronous)
- Read Model 갱신 = RabbitMQ 이벤트, 비동기

commit/claim이 성공해도 잔액·참여 내역은 **다음 블록 채굴 확정 후**에 Read Model에 반영됨. FE는 `POST` 성공 후 관련 `GET` API를 즉시 refetch하고, 이후 10초 polling으로 상태 변화를 감지한다. (`docs/reviews/fe-be-api.md` §4 참고)

---

## 현재 Commit 흐름 상세 분석

```java
// LottoService.commit()
1. validateWalletSubject(auth, address)      ← 403 방어
2. validateCommitRequest(request)            ← 입력 검증
3. Redis IDEM_PREFIX 조회                   ← 중복 요청 방어
4. jackpotChainRpcClient.sendRawTransaction()← HTTP RPC (CB Write 적용)
5. Redis에 idemKey = txId 저장 (24시간 TTL)
6. BusinessEventLogger.info(LOTTO_COMMIT_SUBMITTED)
7. return txId
```

---

## 현재 Claim 흐름 상세 분석

```java
// LottoService.claim()
1. validateWalletSubject(auth, address)      ← 403 방어
2. validateAddress(address)                  ← 주소 검증
3. blockchainReadModelSyncService.syncToTip()← Read Model 최신화 (RPC)
4. DB에서 LottoEntry 조회 (commitHash 기준)
5. validateWalletSubject(auth, entry.wallet) ← 소유권 검증
6. getBlockCount() RPC                       ← 현재 블록 높이
7. 클레임 가능 여부 검증
8. jackpotChainRpcClient.sendRawTransaction()← HTTP RPC (CB Write 적용)
9. BusinessEventLogger.info(LOTTO_CLAIM_SUBMITTED)
10. return LottoClaimResponse
```

**claim에는 멱등키가 없다.** FE 네트워크 오류 등으로 동일 commitHash로 재시도 시, 블록체인 노드가 이미 제출된 TX를 거부하는 것에만 의존하고 있다.

---

## Failure Points

| 실패 지점 | 증상 | 현재 대응 | 보완 필요 |
|----------|------|----------|----------|
| blockchain node HTTP RPC 장애 | `BLOCKCHAIN_RPC_FAILED` 503 | CB Write, 재시도 없음 (쓰기라서 정상) | 로그에 `commitHash` 포함 확인 |
| commit 중복 요청 | 동일 signedTxHex 재전송 | Redis 멱등키 24시간 방어 | ✅ 완료 |
| claim 중복 요청 | 동일 commitHash 재전송 | 없음 — 노드 TX 거부에만 의존 | 멱등키 추가 필요 |
| claim 직후 FE 폴링 | GET /lotto 캐시 히트 → mempool 대기라 잔액 미반영 | 45초 TTL + 블록 확정 후 evict | 의도된 동작, 명문화 |
| syncToTip RPC 실패 (claim 시작 시) | claim 전체 실패 | 예외 전파 | 허용 — 최신 상태 확인 필수 |

---

## Impacted Layers

| 레이어 | 파일 | 변경 성격 |
|--------|------|----------|
| DTO | `LottoClaimRequest.java` | `idempotencyKey` 필드 추가 |
| Service | `LottoService.java` | `claim()`에 멱등키 중복 방어 추가 |
| Config | `application.yml` | 멱등키 TTL 설정 확인 (commit과 동일 `IDEM_TTL_HOURS=24`) |

---

## Implementation Steps

### Step 1 — `LottoClaimRequest` DTO 확인 및 `idempotencyKey` 추가

현재 `LottoClaimRequest`에 `idempotencyKey`가 없다면 추가한다.

```java
// LottoClaimRequest.java (record)
public record LottoClaimRequest(
    String fromAddress,
    String commitHash,
    String signedTxHex,
    String idempotencyKey   // 신규 추가: FE가 요청마다 UUID 생성해 전송
) {}
```

> `idempotencyKey`는 optional 처리하거나, 없으면 `commitHash`를 멱등키로 대체한다. claim은 commitHash당 1회만 가능하므로 `commitHash` 자체가 자연스러운 멱등키다.

**채택 전략**: `commitHash`를 멱등키로 사용 — DTO 변경 없이 구현 가능.

### Step 2 — `LottoService.claim()` 멱등키 추가

```java
public LottoClaimResponse claim(String authenticatedWalletAddress, LottoClaimRequest request) {
    validateWalletSubject(authenticatedWalletAddress, request.fromAddress());
    validateAddress(request.fromAddress());

    // 멱등키 중복 확인 — commitHash 기준 1회만 허용
    String idemKey = IDEM_PREFIX + "claim:" + request.commitHash();
    String existingTxId = redisTemplate.opsForValue().get(idemKey);
    if (existingTxId != null) {
        log.info("lotto claim duplicate request detected, returning cached txId. commitHash={}",
            request.commitHash());
        // 기존 응답을 재구성하거나 409 반환 — 설계 결정 필요, 아래 참고
    }

    blockchainReadModelSyncService.syncToTip();
    // ... 기존 로직 유지 ...

    String claimTxId = jackpotChainRpcClient.sendRawTransaction(request.signedTxHex());

    // 멱등키 저장 — 24시간 TTL (commit과 동일)
    redisTemplate.opsForValue().set(idemKey, claimTxId, IDEM_TTL_HOURS, TimeUnit.HOURS);

    BusinessEventLogger.info(...);
    return new LottoClaimResponse(claimTxId, ...);
}
```

**중복 시 응답 설계 결정:**

| 옵션 | 동작 | 권장 여부 |
|------|------|----------|
| A: 기존 txId로 성공 응답 반환 | FE 입장에서 멱등 처리 | ✅ 권장 |
| B: 409 Conflict 반환 | 명시적 중복 알림 | FE 재처리 로직 필요 |

**채택: 옵션 A** — commit과 동일하게 기존 txId로 `LottoClaimResponse`를 재구성해 반환. 단, `entry.getMatchCount()`, `entry.getRewardJack()` 등은 DB에서 재조회해서 채운다.

### Step 3 — `LottoCommitRequest.idempotencyKey` 존재 여부 확인

현재 `commit()`에서 `request.idempotencyKey()`를 호출하고 있으므로 DTO에 해당 필드가 있음을 코드에서 확인한다. API 문서(`api.md`)에 `idempotencyKey` 필드가 명시되어 있지 않으므로, FE가 실제로 이 필드를 전송하는지 `FE-ssatto/CLAUDE.md` 또는 FE 코드에서 확인한다.

> **주의**: FE가 `idempotencyKey`를 전송하지 않으면 `request.idempotencyKey()`는 null → Redis 키가 `IDEM_PREFIX + null` 이 됨 → 전체 commit 요청이 단일 키로 충돌할 수 있음. 반드시 null 가드 추가.

```java
// commit() null 가드 추가
String idemKey = StringUtils.hasText(request.idempotencyKey())
    ? IDEM_PREFIX + request.idempotencyKey()
    : IDEM_PREFIX + request.signedTxHex().substring(0, 16); // fallback: txHex prefix
```

### Step 4 — 로깅 보강 (claim 실패 경로)

`api.md`에서 503이 RPC 장애 시 반환됨을 명시하고 있다. claim RPC 실패 시 `commitHash`가 로그에 포함되는지 확인한다.

`GlobalExceptionHandler` 또는 `JackpotChainHttpRpcClient.logRpcFailure`에서 `commitHash` MDC 추가 여부를 확인하고, 없으면 `LottoService.claim()`에서 직접 로깅한다.

```java
try {
    claimTxId = jackpotChainRpcClient.sendRawTransaction(request.signedTxHex());
} catch (BusinessException e) {
    log.error("lotto claim rpc failed. commitHash={} fromAddress={}",
        request.commitHash(), request.fromAddress());
    throw e;
}
```

### Step 5 — `api.md` 계약 보완

`POST /lotto/claim` 응답에 `claimTxId`, `matchCount`, `rewardJack`, `claimedAt` 필드가 포함됨을 명시한다. 현재 api.md에 claim 응답 스펙이 없으므로 추가.

---

## Test Checklist

### 단위 테스트 (기존 `LottoServiceTest.java` 확장)

| 케이스 | 검증 |
|-------|------|
| claim 정상 제출 | RPC 호출, idemKey Redis 저장, `LOTTO_CLAIM_SUBMITTED` 로그 |
| claim 중복 요청 (idemKey 존재) | RPC 호출 없음, 기존 txId 반환 |
| commit `idempotencyKey` null 시 | NPE 없음, fallback 키 사용 |
| claim 가능 구간 밖 요청 | `InvalidLottoRequestException` |
| RPC 장애 시 claim | `BusinessException(BLOCKCHAIN_RPC_FAILED)`, commitHash 로그 확인 |

### 통합 검증 (로컬 Docker Compose 실행)

```bash
docker compose --env-file .env.local -f docker-compose.local.yml up -d
```

**시나리오 1 — commit 정상 흐름**
1. `POST /api/v1/lotto/commit` → 200, `commitHash` 수신
2. BE 로그에 `LOTTO_COMMIT_SUBMITTED`, `txId`, `walletAddress` 포함 확인
3. Redis `cli KEYS lotto:idem:*` → 해당 멱등키 저장 확인

**시나리오 2 — commit 중복 방지**
1. 동일 요청으로 `POST /lotto/commit` 재전송
2. BE 로그에 `duplicate request detected` 확인
3. 동일 txId 반환, RPC 호출 없음 확인

**시나리오 3 — claim 정상 흐름**
1. WINNING 엔트리 준비 (N+18 블록 대기)
2. `GET /lotto/entries/{hash}/claim-context` → 컨텍스트 수신
3. FE signed version=5 TX 생성 후 `POST /lotto/claim` → 200
4. BE 로그에 `LOTTO_CLAIM_SUBMITTED`, `txId`, `commitHash` 확인
5. Redis `cli KEYS lotto:idem:claim:*` → 멱등키 저장 확인

**시나리오 4 — claim 중복 방지**
1. 동일 commitHash로 `POST /lotto/claim` 재전송
2. BE 로그에 `duplicate request detected` 확인
3. 동일 txId 반환, RPC 호출 없음 확인

**시나리오 5 — claim 이후 FE 상태 갱신 흐름 확인**
1. claim 성공 직후 FE `GET /lotto/entries` refetch → 엔트리 claimed=true 표시 확인 (블록 확정 후)
2. `GET /wallet?addresses=` → 블록 확정 전 잔액 미반영 확인 (의도된 mempool 대기 동작)
3. 블록 채굴 확정 후 → `wallet-balance` evict → `GET /wallet` 재조회 → 잔액 반영 확인

---

## Observability Checklist

- [ ] `POST /lotto/commit` 성공 시 `LOTTO_COMMIT_SUBMITTED` INFO 로그 출력
- [ ] `POST /lotto/claim` 성공 시 `LOTTO_CLAIM_SUBMITTED` INFO 로그 출력
- [ ] claim RPC 실패 시 `commitHash` + `fromAddress` ERROR 로그 출력
- [ ] commit/claim 중복 요청 시 `duplicate request detected` INFO 로그 출력
- [ ] Redis 멱등키 (`lotto:idem:`, `lotto:idem:claim:`) TTL 24시간 확인

---

## Done Criteria

- [ ] `LottoService.claim()`에 `commitHash` 기반 멱등키 중복 방지 추가
- [ ] `LottoService.commit()`의 `idempotencyKey` null 가드 확인 및 보완
- [ ] claim RPC 실패 시 `commitHash` 포함 에러 로그 확인
- [ ] 단위 테스트 5케이스 작성 및 통과
- [ ] `docker-compose.local.yml` 기반 시나리오 1~5 PASS
- [ ] `docs/result/lotto-commit-claim-rpc-2026-03-31.md` 한국어 결과 문서 작성

---

## After implementation

`docker-compose.local.yml`을 실행해서 아래 시나리오를 검증한다:

```bash
docker compose --env-file .env.local -f docker-compose.local.yml up -d
```

- commit 정상 제출 + 멱등키 저장 확인
- commit 중복 요청 → 기존 txId 반환, RPC 미호출 확인
- claim 정상 제출 + Redis 멱등키 저장 확인
- claim 중복 요청 → 기존 txId 반환, RPC 미호출 확인
- 블록 확정 후 wallet-balance evict → 잔액 갱신 확인

`docs/result/lotto-commit-claim-rpc-2026-03-31.md`를 한국어로 작성한다:
- Overview: 무엇을 왜 했는지
- Changed Files: 변경한 파일과 이유
- Tests Run: 시나리오별 Before/After
- Failed / Unresolved: 미해결 이슈
- Next Steps: claim 멱등 응답 재구성 방식 개선 여지
