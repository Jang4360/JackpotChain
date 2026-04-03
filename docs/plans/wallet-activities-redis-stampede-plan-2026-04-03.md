# Wallet Activities Redis Stampede Mitigation Plan (2026-04-03)

## Goal

- `wallet activities` 캐시에 짧은 TTL을 유지하되, 만료 순간 동시 miss가 DB로 몰리는 stampede를 줄인다.
- app2 + round robin 환경에서 인스턴스 간에도 miss collapse가 되도록 Redis lock을 사용한다.
- 5000~10000 VU 구간에서 cache off / cache on 차이를 다시 측정한다.

## Design

1. 단순 `@Cacheable` 대신 `WalletActivitiesCacheService`를 둔다.
2. 캐시 미스 시:
   - Redis lock key를 `setIfAbsent`로 획득한 인스턴스만 DB 조회
   - 나머지 인스턴스는 짧게 대기 후 cache 재조회
3. wait timeout 내 캐시가 채워지면 DB를 다시 치지 않고 바로 응답한다.
4. 블록 생성 이벤트 시 `wallet-activities` cache region을 전체 evict한다.

## Config

- `WALLET_ACTIVITIES_CACHE_ENABLED`
- `WALLET_ACTIVITIES_CACHE_TTL_SECONDS`
- `WALLET_ACTIVITIES_CACHE_LOCK_TTL_MILLIS`
- `WALLET_ACTIVITIES_CACHE_WAIT_TIMEOUT_MILLIS`
- `WALLET_ACTIVITIES_CACHE_POLL_INTERVAL_MILLIS`

## Test Design

### Baseline

- cache disabled
- `pool60 / pending400`
- existing `probe_db_read_3000_4500_mid.js`

### Stampede-safe Cache

- cache enabled
- TTL 15s or 30s from start
- same 3000~4500 script first
- if stable, run `probe_db_read_5000_10000.js`

## Success Criteria

- cache enabled에서 `db_read_success_count` 증가
- `db_read_timeout_rate` 감소
- `Hikari Pending` 피크 감소
- `Hikari Acquire p95` 감소

## Notes

- Redis가 유의미해지려면 같은 hot key가 반복 조회되어야 한다.
- key cardinality가 높거나 TTL이 너무 짧으면 cache benefit보다 miss/stampede cost가 커질 수 있다.
