# 캐시 전략 개선 — lotto-overview TTL-only, 지갑 잔액 새 블록 evict

> 작성일: 2026-03-31 (v2 — 2026-03-31 수정)
> 대상: `BE-ssatto`
> 기준: `CacheConfig.java`, `LottoService.java`, `WalletService.java`, `BlockSyncListener.java`, `docs/educates/infra/redis.md`

---

## Goal

1. `GET /lotto` (`LottoService.getOverview`) — 호출마다 3 RPC 발생 → **TTL-only 캐시**로 RPC 절감
2. `GET /wallet` (`WalletService.loadWalletSummary`) — 지갑 JACK/POT 잔액은 실시간성 요구 → **블록 채굴 확정 시점에 evict**
3. commit/claim 직후 `@CacheEvict`는 적용하지 않는다 — mempool 대기 상태라 evict해도 RPC가 이전 잔액을 그대로 반환하므로 비용만 발생하고 신선도 개선이 없음

---

## 설계 근거 — commit/claim evict가 의미 없는 이유

```
commit TX 제출 (RPC)
    │
    ▼
blockchain node mempool (대기)
    │  블록 미채굴
    ▼
getBalances(addr) RPC → 여전히 이전 잔액 반환
```

캐시를 비워도 다음 RPC 응답은 동일하다. 잔액이 실제로 변하는 시점은 **블록 채굴 확정 후**이며, 그 이벤트는 RabbitMQ를 통해 수신된다.

---

## 아키텍처 확인 — 새 블록 이벤트 경로

현재 코드: HTTP webhook(`POST /internal/new-block`)이 **없음**.  
실제 경로는 **RabbitMQ `BlockSyncListener`**:

```
blockchain node
    │ node.block.created 이벤트 publish
    ▼
RabbitMQ (block.sync.queue)
    │
    ▼
BlockSyncListener.onBlockCreated()   ← 여기서 evict 추가
    │
    ▼
BlockchainReadModelSyncService.syncToTip()
```

---

## Scope

- `BE-ssatto` 레이어만 수정
- FE, blockchain, Nginx 코드 변경 없음, DB 스키마 변경 없음

---

## Reference Specs

- `docs/records/architecture.md` — BE 캐시 현황 (Redis: challenge TTL, session cache)
- `docs/educates/infra/redis.md` — Cache-Aside 패턴, TTL 전략, Cache Stampede 설명
- `BE-ssatto/CLAUDE.md` — `@Cacheable` 명시적 TTL·eviction 전략 필수 규칙
- `docs/reviews/monitoring.md` — 단순 조회 성공 로그 금지, 메트릭 사용 정책

---

## 현재 캐시 현황 (`CacheConfig.java`)

| 캐시명 | TTL | 상태 |
|--------|-----|------|
| `blockHash` | 10분 | 운영 중 (불변 데이터, 변경 없음) |
| `block` | 10분 | 운영 중 (불변 데이터, 변경 없음) |
| `dashboard` | 3초 | 운영 중 (실시간 데이터 포함) |
| `lotto-overview` | — | **미구현 → 신규 추가** |
| `wallet-balance` | — | **미구현 → 신규 추가** |

---

## TTL 설계

### 데이터별 변화 주기와 stale 허용 기준

| 데이터 | 변화 주기 | stale 허용 | 캐시 전략 |
|--------|----------|-----------|----------|
| 잭팟풀 (`getJackpotPool`) | 블록 채굴마다 | 30~60초 OK | lotto-overview TTL 내 포함 |
| 로또 참여 통계 (`getLottoInfo`) | 블록 채굴마다 | 30~60초 OK | lotto-overview TTL 내 포함 |
| 지갑 잔액 (`getBalances`) | 블록 채굴 확정 시 | 블록 채굴 전까지만 허용 | 새 블록 이벤트에서 evict |

### 결정된 TTL

| 캐시명 | TTL | 근거 |
|--------|-----|------|
| `lotto-overview` | **45초** | 블록 주기 30~60초 평균 중간값. TTL-only, evict 없음 |
| `wallet-balance` | **60초** | 블록 주기 상한 기준 fallback TTL. 정상 경로는 새 블록 이벤트에서 evict |

> **`lotto-overview` 45초 선택 이유**: 블록 주기 30~60초의 중간값. 너무 짧으면 캐시 효과가 없고(10초면 블록 생성 전에도 자주 만료), 너무 길면(60초+) 블록 생성 후에도 낡은 통계가 노출됨. 45초는 블록이 30초에 생성되는 경우 최대 15초 stale, 60초 생성의 경우 TTL 만료 전에 블록이 뜨는 구조.

> **`wallet-balance` 60초 TTL**: 새 블록 evict가 정상 작동하면 TTL이 먼저 도달하지 않는다. TTL은 evict 누락/Redis 장애 시 최악의 경우 fallback으로서 동작한다.

---

## Impacted Layers

| 레이어 | 파일 | 변경 성격 |
|--------|------|----------|
| Config | `BE-ssatto/.../global/config/CacheConfig.java` | `lotto-overview` 45초, `wallet-balance` 60초 등록 |
| Service | `BE-ssatto/.../domain/lotto/service/LottoService.java` | `@Cacheable("lotto-overview", key="#address")` 추가 |
| Service | `BE-ssatto/.../domain/wallet/service/WalletService.java` | `@Cacheable("wallet-balance", key="#wallet.address")` 또는 `getBalances` 래핑 추가 |
| Listener | `BE-ssatto/.../domain/blockchain/service/BlockSyncListener.java` | `@CacheEvict(value="wallet-balance", allEntries=true)` 추가 |

---

## Failure Points

| 실패 지점 | 증상 | 대응 |
|----------|------|------|
| Redis 불가 | Cache miss → RPC 직접 호출 → 느려지지만 서비스 유지 (Graceful Degradation) | `allkeys-lru` + `restart: unless-stopped` 유지 |
| RabbitMQ 불가 | 새 블록 이벤트 미수신 → wallet-balance evict 누락 → 최대 60초 stale (TTL fallback) | 60초 TTL fallback 허용 정책으로 수용 |
| `wallet-balance` evict 누락 | 최대 60초 stale 후 TTL 만료로 자동 갱신 | TTL fallback으로 수용 |
| `allEntries=true` 성능 | 전 주소 캐시 동시 삭제 → 다음 주기 일시적 RPC 증가 | 사용자 규모(수십 명) 수준에서 허용 |
| `lotto-overview` stale | 최대 45초 내 잭팟풀·통계 낡은 값 | 명시적 허용 — 비즈니스 임팩트 없음 |

---

## Implementation Steps

### Step 1 — `CacheConfig.java` 캐시 등록

```java
return RedisCacheManager.builder(connectionFactory)
    .cacheDefaults(base)
    .withInitialCacheConfigurations(Map.of(
        "blockHash",       base.entryTtl(Duration.ofMinutes(10)),
        "block",           base.entryTtl(Duration.ofMinutes(10)),
        "dashboard",       base.entryTtl(Duration.ofSeconds(3)),
        "lotto-overview",  base.entryTtl(Duration.ofSeconds(45)),   // 신규
        "wallet-balance",  base.entryTtl(Duration.ofSeconds(60))    // 신규
    ))
    .build();
```

---

### Step 2 — `LottoService.getOverview` — TTL-only 캐시 적용

```java
/**
 * [캐시 정책]
 * - 캐시: lotto-overview, 키: walletAddress
 * - TTL: 45초 (블록 주기 30~60초 중간값)
 * - evict 없음: commit/claim 직후 잔액은 mempool 대기라 RPC 재조회해도 동일 값 반환
 * - stale 허용: 잭팟풀·통계는 최대 45초 stale 허용, 지갑 잔액은 wallet-balance 캐시 분리
 */
@Cacheable(value = "lotto-overview", key = "#address")
@Transactional(readOnly = true)
public LottoOverviewResponse getOverview(String authenticatedWalletAddress, String address) {
    validateAddress(address);
    validateWalletSubject(authenticatedWalletAddress, address);
    // 캐시 미스 시에만 실행
    JackpotChainBalances balances = jackpotChainRpcClient.getBalances(address);
    JackpotChainJackpotPool jackpotPool = jackpotChainRpcClient.getJackpotPool();
    JackpotChainLottoInfo lottoInfo = jackpotChainRpcClient.getLottoInfo();
    return new LottoOverviewResponse(
        balances.jackSatoshi(),
        balances.potSatoshi(),
        jackpotPool.balanceSatoshi(),
        lottoInfo.totalEntries(),
        lottoInfo.payoutCount(),
        List.of()
    );
}
```

> **Spring AOP self-invocation 주의**: `@Cacheable`은 Controller가 직접 호출하는 `public` 메서드에 붙여야 프록시가 동작한다. 현재 Controller → `getOverview(auth, address)` 직접 호출 구조이므로 문제 없음.
>
> **보안 확인**: `validateWalletSubject(auth, address)`는 메서드 바디 내에서 실행된다. `@Cacheable`은 메서드 바디 실행 자체가 아니라 반환값만 스킵하므로, 캐시 히트 시에도 검증은 **수행되지 않는다**.  
> → `getOverview` 캐시 키를 `#address`로 쓰는 경우, 인증된 사용자가 자신 주소로만 조회하므로 다른 사람의 캐시 키와 충돌하지 않는다. 안전.

---

### Step 3 — `WalletService` 지갑 잔액 캐시 적용

`loadWalletSummary`는 private 메서드이므로 `@Cacheable` 직접 적용 불가 (Spring AOP 프록시 미적용).  
`getBalances` RPC 호출 부분을 캐시 적용 가능한 public 메서드로 분리하거나, `WalletService.getWallets`에 캐시를 적용한다.

**채택 방식**: 캐시를 `getBalances` 래핑 메서드에 적용 — `JackpotChainRpcClient.getBalances`는 이미 public이므로 `RpcClient` 레벨에서 `@Cacheable` 적용이 가장 깔끔.

```java
// JackpotChainHttpRpcClient.java (또는 선택적으로 WalletService에 위임 메서드 추출)
@Cacheable(value = "wallet-balance", key = "#address")
public JackpotChainBalances getBalances(String address) {
    // 기존 RPC 호출 로직 유지
}
```

> `getBalances`는 `LottoService.getOverview`에서도 호출하므로 RpcClient 레벨 캐시를 적용하면 lotto-overview와 wallet-balance 캐시가 각자 다른 캐시에 중복 저장된다. lotto-overview는 응답 전체를 45초 저장, wallet-balance는 잔액만 60초 저장하는 구조로 분리된다. 이 중복은 허용 가능 — 각각 다른 목적(lotto 페이지 전체 vs. 지갑 잔액 갱신)을 가짐.

---

### Step 4 — `BlockSyncListener` — 새 블록 수신 시 지갑 잔액 evict

```java
@Slf4j
@Component
@RequiredArgsConstructor
public class BlockSyncListener {

    private final BlockchainReadModelSyncService syncService;

    @CacheEvict(value = "wallet-balance", allEntries = true)  // 신규 추가
    @RabbitListener(queues = RabbitMQConfig.QUEUE_BLOCK_SYNC, containerFactory = "blockSyncContainerFactory")
    public void onBlockCreated(Message message) {
        String payload = new String(message.getBody(), StandardCharsets.UTF_8);
        log.info("[BlockSyncListener] node.block.created 수신 — syncToTip 트리거. payload={}", payload);
        syncService.syncToTip();
    }
}
```

> **`allEntries=true` 선택 이유**: 새 블록을 통해 **어떤 주소의 잔액이 변했는지 알 수 없다**. 채굴 보상, 로또 보상, 일반 전송 등 블록 내 TX가 다수 지갑에 영향을 준다. 특정 키만 evict하는 것이 불가능하므로 전체 무효화가 올바른 선택.  
> **성능 우려**: 동시 접속 수십 명 규모에서는 블록당 전체 캐시 삭제 후 RPC 재조회 비용이 허용 가능하다.

---

### Step 5 — stale data 허용 기준 정리 (Javadoc)

`LottoService.getOverview`와 `JackpotChainHttpRpcClient.getBalances`에 캐시 정책 Javadoc 추가:

```java
/**
 * [캐시 정책 — wallet-balance]
 * - TTL: 60초 (fallback, 새 블록 이벤트 evict가 정상 경로)
 * - evict: BlockSyncListener.onBlockCreated() — 새 블록 확정 시 전체 무효화
 * - stale 허용: 블록 채굴 전까지만. 블록 확정 즉시 evict로 갱신됨
 * - 불허: commit/claim 직후 evict — mempool 대기 상태라 RPC 재조회해도 이전 잔액 반환
 */
```

---

### Step 6 — Micrometer 캐시 적중률 메트릭

`application.yml`에서 Actuator + Micrometer 자동 감지 여부 확인:

```yaml
management:
  metrics:
    cache:
      instrument: true   # 기본값 true — RedisCacheManager 자동 바인딩 여부 확인 필요
```

`RedisCacheManager`는 자동 바인딩이 안 될 수 있으므로, 로컬 테스트 후 `/actuator/prometheus`에서 아래 메트릭 존재 확인:

```
cache_gets_total{name="lotto-overview",result="hit"}
cache_gets_total{name="lotto-overview",result="miss"}
cache_gets_total{name="wallet-balance",result="hit"}
cache_gets_total{name="wallet-balance",result="miss"}
```

수동 바인딩이 필요하면 `CacheConfig.java`에 `@PostConstruct`로 등록.

---

## Test Checklist

### 단위 테스트 (신규 추가)

파일: `src/test/java/.../lotto/service/LottoServiceTest.java` (기존 파일 확장)

| 케이스 | 검증 |
|-------|------|
| `getOverview` 2회 동일 주소 | `getBalances` RPC `times(1)` 호출 |
| `getOverview` TTL 45초 후 | `getBalances` RPC 재호출 |
| `getWallets` 2회 동일 주소 | `getBalances` RPC `times(1)` 호출 |
| `onBlockCreated` 수신 후 `getWallets` | `getBalances` RPC 재호출 (evict 동작) |
| A 주소 onBlockCreated → B 주소 조회 | B 주소도 RPC 재호출 (`allEntries=true` 효과) |

> `@Cacheable`·`@CacheEvict` 테스트는 단위 테스트로 불가 — `@SpringBootTest` + `TestContainers` (Redis) 또는 embedded Redis 사용. 기존 테스트 방식에 맞춤.

### 통합 검증 (로컬 Docker Compose 실행)

```bash
docker compose --env-file .env.local -f docker-compose.local.yml up -d
```

**시나리오 1 — lotto-overview 캐시 적중**
1. `GET /api/v1/lotto?address={addr}` 첫 호출 → 응답 확인
2. 즉시 재호출 → BE 로그에 RPC 호출 로그 없음 (캐시 히트)
3. 45초 대기 → 재호출 → RPC 호출 로그 재출력 (TTL 만료)

**시나리오 2 — wallet-balance 캐시 히트**
1. `GET /api/v1/wallet?addresses={addr}` 첫 호출 → 응답 확인
2. 즉시 재호출 → `getBalances` RPC 로그 없음

**시나리오 3 — 새 블록 수신 후 wallet-balance evict**
1. `GET /api/v1/wallet?addresses={addr}` 호출 (캐시 워밍)
2. 블록 채굴 대기 → `BlockSyncListener` 로그 확인
3. `GET /api/v1/wallet?addresses={addr}` 재호출 → `getBalances` RPC 로그 재출력 (evict 동작)
4. 이후 즉시 재호출 → RPC 로그 없음 (새 캐시 워밍 완료)

**시나리오 4 — commit 직후 캐시 유지 확인 (evict 미적용 확인)**
1. `GET /api/v1/lotto?address={addr}` 호출 (캐시 워밍)
2. `POST /api/v1/lotto/commit` 제출
3. 즉시 `GET /api/v1/lotto?address={addr}` 재호출 → RPC 로그 없음 (캐시 유지, evict 미적용 의도)

**시나리오 5 — Prometheus 메트릭 확인**
1. `GET /actuator/prometheus` 조회
2. `cache_gets_total{name="lotto-overview"}`, `cache_gets_total{name="wallet-balance"}` 존재 확인
3. 시나리오 1~3 이후 hit/miss 카운터 증가 확인

---

## Observability Checklist

- [ ] `cache_gets_total{name="lotto-overview",result="hit"}` 메트릭 존재
- [ ] `cache_gets_total{name="wallet-balance",result="hit"}` 메트릭 존재
- [ ] 캐시 히트 시 `getBalances` RPC 호출 로그 미출력
- [ ] 새 블록 수신 후 `getBalances` RPC 재호출 로그 출력

> `monitoring.md` 정책: 단순 조회 성공 로그 금지 → RPC 정상 응답 INFO 추가 없음. 메트릭으로 대체.

---

## Done Criteria

- [ ] `CacheConfig.java` — `lotto-overview` 45초, `wallet-balance` 60초 등록
- [ ] `LottoService.getOverview` — `@Cacheable("lotto-overview", key="#address")` + Javadoc 캐시 정책 명시
- [ ] `JackpotChainHttpRpcClient.getBalances` (또는 위임 메서드) — `@Cacheable("wallet-balance", key="#address")`
- [ ] `BlockSyncListener.onBlockCreated` — `@CacheEvict(value="wallet-balance", allEntries=true)`
- [ ] Micrometer hit/miss 메트릭 `/actuator/prometheus` 확인 가능
- [ ] 단위 테스트 5케이스 작성 및 통과
- [ ] `docker-compose.local.yml` 기반 시나리오 1~5 PASS
- [ ] `docs/result/cache-evict-lotto-overview-2026-03-31.md` 한국어 결과 문서 작성

---

## After implementation

```bash
docker compose --env-file .env.local -f docker-compose.local.yml up -d
```

검증 시나리오:
- lotto-overview 캐시 적중: 동일 주소 연속 조회 시 RPC 로그 없음
- wallet-balance 캐시 적중: 동일 주소 연속 조회 시 RPC 로그 없음
- 새 블록 수신: `getBalances` RPC 재호출 확인
- commit 직후 캐시 유지: RPC 로그 없음 (evict 미적용 의도 검증)
- Prometheus: `cache_gets_total` hit/miss 메트릭 존재 확인

`docs/result/cache-evict-lotto-overview-2026-03-31.md`를 한국어로 작성:
- Overview: 무엇을 왜 했는지
- Changed Files: 변경한 파일과 이유
- Tests Run: 시나리오별 Before/After, hit rate
- Failed / Unresolved: 미해결 이슈
- Next Steps: Cache Stampede 모니터링 기준, `allEntries=true` → 주소별 evict 전환 조건
