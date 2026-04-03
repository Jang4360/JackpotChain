# Wallet Activities Redis Cache Plan (2026-04-03)

## Goal

- `/v1/wallet/{address}/activities` read path에 Redis 캐시를 적용해 DB read 부하를 줄인다.
- dev perf 환경에서도 캐시를 끄고/켜고 비교 가능하도록 구성한다.
- 블록 생성 시 오래된 활동 목록이 남지 않도록 캐시 무효화 경로를 추가한다.

## Scope

- wallet activities API 응답을 Redis cache로 read-through 처리
- cache key: `authenticatedWalletAddress + address + cursor + size + type`
- 짧은 TTL 적용
- block sync 시 `wallet-activities` cache 전체 evict
- perf start script에서 `SPRING_CACHE_TYPE=redis`와 TTL을 env로 주입 가능하게 변경

## Implementation

1. `WalletService.getActivities(...)`에 `@Cacheable("wallet-activities")` 적용
2. `CacheConfig`에 `wallet-activities` cache name 및 TTL 추가
3. `application-dev.yml`에서 `spring.cache.type`을 env 기반으로 변경
4. `BlockSyncListener`에서 새 블록 반영 시 `wallet-activities` cache evict
5. `start-db-read-app2-rr.sh`에서 cache type / TTL env를 컨테이너로 전달

## Perf Test Plan

1. baseline
   - `SPRING_CACHE_TYPE=none`
   - 기존 `pool60 / pending400`
2. redis cache
   - `SPRING_CACHE_TYPE=redis`
   - `WALLET_ACTIVITIES_CACHE_TTL_SECONDS=3`부터 시작
3. compare
   - `db_read_success_count`
   - `db_read_timeout_rate`
   - `Hikari Pending`
   - `Hikari Acquire p95`
   - `DB CPU`

## Expected Outcome

- cache hit가 늘면 DB query 수와 connection hold time이 줄어들어야 한다.
- 그 결과 `pending`, `acquire p95`, `timeout rate`가 내려가야 한다.
- 효과가 없다면 이 API는 짧은 TTL cache만으로는 해결되지 않는 구조라는 뜻이다.
