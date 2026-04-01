# JackpotChain 성능 개선 계획 (Virtual Thread + 병렬 처리 적용)

> 작성일: 2026-03-31
> 테스트 대상 API: `dashboard`, `lotto_overview`, `lotto_entries`

---

## 1. 개선 배경 및 목표

**기존 성능 한계의 근본 원인 분석:**
1. **직렬 RPC 호출**: `dashboard`는 23회, `lotto` 관련 API는 3회의 블록체인 노드 RPC 호출을 직렬로 수행하여 응답 시간이 매우 길어짐.
2. **DB 커넥션 풀 고갈**: `lotto_overview`와 `lotto_entries` 등은 `@Transactional`로 인해 DB 커넥션을 획득한 상태로 긴 RPC 호출을 대기하게 됨. 이로 인해 100~500 VU의 부하가 발생하면 HikariPool이 순식간에 고갈되고 다른 요청들이 500 Timeout 에러를 반환.
3. **스레드 풀 포화**: Spring의 기본 OS 스레드 풀 최대치는 200이며 각 스레드는 약 1MB 메모리를 점유함. 다량의 요청이 I/O(네트워크 RPC)를 대기하면서 1000 VU 환경에서 심각한 스레드 경합 붕괴가 발생.

**개선 목표:**
가벼운 **가상 스레드(Virtual Threads)**와 **CompletableFuture**를 도입하여 독립적인 다중 RPC 호출을 병렬로 처리함으로써,
1. API 응답 시간 레이턴시의 극적인 단축
2. DB 커넥션 점유 시간 최소화를 통한 HikariPool 병목 해소
3. OS 스레드 경합 없이 1000 VU 부하 테스트 통과  

이를 확인하기 위해 기존 Phase 1, 2를 유지한 채, 병렬 처리와 캐시의 효과를 명확히 분리하여 4개의 Phase로 성능을 재측정한다.

---

## 2. 성능 테스트 단계 (Phases)

### Phase 1: Baseline (순정 상태)
- **상태**: 성능 관련 최적화 코드가 없는 상태 (직렬 RPC 호출, 캐시 없음, 커넥션 풀 없음)
- **목적**: 성능 지표의 기준점 확인

### Phase 2: HTTP 커넥션 풀 적용
- **상태**: Apache HttpClient 5를 사용한 TCP 커넥션 풀 적용 상태
- **목적**: 매 RPC 호출마다 소켓을 생성하는 오버헤드 제거 효과 확인

### Phase 3: 가상 스레드 + CompletableFuture 병렬 처리 (Redis 캐시 OFF)
- **목표**: 캐시 효과라는 변인을 제거한 상태에서, 순수하게 가상 스레드와 병렬 처리가 레이턴시 단축과 커넥션/스레드 풀 병목 해소에 미치는 효과를 확인한다.
- **측정 부하**: 200 VU, 500 VU, 1000 VU
- **구현 방안**:
  1. `application-local.yml`을 통해 가상 스레드 활성화 (`spring.threads.virtual.enabled: true`)
  2. `Redis` 캐시 관련 설정 주석 처리 (혹은 `spring.cache.type=none`으로 비활성화). 단순 DB 및 직접 병렬 RPC의 성능 점검.
  3. `BlockchainQueryService.java` 내 `getRecentBlocks()` 10개 블록/해시 조회를 `CompletableFuture` 병렬 처리로 리팩토링.
  4. `LottoService.java` 등 `lotto` 관련 API 내의 다중 조회 (`getBalances`, `getJackpotPool`, `getLottoInfo` 등) 역시 `CompletableFuture` 부분 병렬화 구현.

### Phase 4: 병렬 처리 + Redis 캐시 ON (최종 최적화)
- **목표**: 가상 스레드 기반 병렬 처리 구조 위에 블록/대시보드 Redis 캐시를 다시 활성화하여 극강의 최적화 상태를 구성한다. 1000 VU 부하에서 시스템이 붕괴하지 않고 목표 기준(p95 < 500ms, 실패율 < 1%) 내에 들어오는지 확인한다.
- **측정 부하**: 200 VU, 500 VU, 1000 VU
- **구현 방안**:
  1. Phase 3에서 주석 처리했던 Redis Cache 설정 및 `@Cacheable` 어노테이션 복구.
  2. 캐시 히트/미스가 결합된 병렬 처리 동작 확인.

---

## 3. 구현 세부 계획

### 3-1. 가상 스레드 활성화
`BE-ssatto/src/main/resources/application-local.yml`
```yaml
spring:
  threads:
    virtual:
      enabled: true
```

### 3-2. Dashboard 병렬 처리 적용 (BlockchainQueryService)
`dashboard`에서 10개의 최신 블록을 조회할 때 발생하는 20회의 직렬 RPC를 병렬화한다.
```java
// AS-IS: 직렬 순회
for (long height = currentHeight; height >= startHeight; height--) {
    String blockHash = jackpotChainRpcClient.getBlockHash(height);
    JackpotChainBlock block = jackpotChainRpcClient.getBlock(blockHash);
    // ...
}

// TO-BE: CompletableFuture + Virtual Threads 병렬 처리
List<CompletableFuture<BlockchainDashboardBlockResponse>> futures = 
    LongStream.rangeClosed(startHeight, currentHeight)
        .boxed()
        .map(height -> CompletableFuture.supplyAsync(() -> {
            String hash = jackpotChainRpcClient.getBlockHash(height);
            JackpotChainBlock block = jackpotChainRpcClient.getBlock(hash);
            return new BlockchainDashboardBlockResponse(...);
        }))
        .toList();

List<BlockchainDashboardBlockResponse> blocks = futures.stream()
        .map(CompletableFuture::join)
        .sorted(Comparator.comparingLong(BlockchainDashboardBlockResponse::height).reversed())
        .toList();
```

### 3-3. Lotto API 병렬 처리 적용
`lotto_overview`와 `lotto_entries`에서 실행되는 복수의 RPC 및 DB 조회를 병렬화해 `@Transactional` 유지 시간을 최소화한다.
```java
// CompletableFuture를 사용하여 의존성이 없는 RPC 호출 병렬 실행
var balancesFuture = CompletableFuture.supplyAsync(() -> jackpotChainRpcClient.getBalances(address));
var poolFuture = CompletableFuture.supplyAsync(() -> jackpotChainRpcClient.getJackpotPool());
var infoFuture = CompletableFuture.supplyAsync(() -> jackpotChainRpcClient.getLottoInfo());

// 모두 완료될 때까지 대기
CompletableFuture.allOf(balancesFuture, poolFuture, infoFuture).join();

var balances = balancesFuture.get();
var jackpotPool = poolFuture.get();
var lottoInfo = infoFuture.get();
```

---

## 4. 단계별 측정 절차

1. **테스트 데이터 준비**: `perf/setup/refresh_tokens.py`를 실행하여 15분 수명의 JWT 토큰 갱신.
2. **부하 시나리오 실행**: `k6` 환경에서 `VU` 수치를 200, 500, 1000으로 조정하며 각 측정을 수행.
3. **결과 기록**: `perf/docs/results.md` 및 JSON 로깅 파일에 p95 지연 시간 및 HTTP 실패율(특히 500 에러) 기록. 
4. **분석**: 가상 스레드 병렬화(Phase 3)가 HikariPool 500 에러를 얼마나 감소시키는지 파악 후, 캐시 온전 적용(Phase 4)으로 마무리 성능 비교.

| 단계 | 테스트 환경 | 대상 VU | 예상 효과 (p95 / 실패율) |
|---|---|---|---|
| Phase 3 | 가상 스레드 병렬화 (Cache OFF) | 200 / 500 / 1000 | I/O 블로킹 스레드 반환, HikariPool 점유 시간 단축 기대 (p95 대폭 단축) |
| Phase 4 | 가상 스레드 병렬화 (Cache ON) | 200 / 500 / 1000 | 완전 최적화 상태, 1000VU 붕괴 극복 및 안정적 응답 기대 |
