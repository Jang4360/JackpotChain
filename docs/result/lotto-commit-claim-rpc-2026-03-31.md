# Lotto Commit / Claim RPC Idempotency Result

## Overview

- `LottoService.commit()` now safely falls back to the first 16 characters of `signedTxHex` when `idempotencyKey` is null or blank.
- `LottoService.claim()` uses `commitHash` as the claim idempotency key and returns the cached `claimTxId` for duplicate requests without re-sending the raw transaction.
- Monitoring composition stays on the single-host model: one `jc-cadvisor` instance in `docker-compose.monitoring.yml` covers dev and prod containers on the shared EC2 host.

## Changed Files

- `BE-ssatto/src/main/java/ssatto/BE_ssatto/domain/lotto/service/LottoService.java`
  - `commit()` adds null/blank guard for `idempotencyKey` and uses a `signedTxHex` prefix fallback.
  - `claim()` caches by `commitHash`, skips duplicate RPC submission, and returns the stored `claimTxId`.
- `BE-ssatto/src/test/java/ssatto/BE_ssatto/domain/lotto/service/LottoServiceTest.java`
  - Added `StringRedisTemplate` and `ValueOperations` mocks.
  - Added `commitIdempotencyKeyNullFallbackUsesSignedTxHexPrefix()`.
  - Added `claimDuplicateCommitHashReturnsCachedTxIdWithoutRpc()`.
  - Updated existing commit/claim tests to verify Redis idempotency interactions.
- `docs/educates/monitoring/metrics.md`
  - Added the 2026-03-31 implementation note describing why a single `jc-cadvisor` instance is kept for the shared EC2 host.

## Tests Run

- `cd C:\Users\SSAFY\S14P21E202\BE-ssatto`
- `.\gradlew test --tests "ssatto.BE_ssatto.domain.lotto.service.LottoServiceTest" --no-daemon` -> success
- `.\gradlew compileJava --no-daemon` -> success
- `docker compose -f C:\Users\SSAFY\S14P21E202\docker-compose.local.yml config --quiet` -> success
- `docker compose -f C:\Users\SSAFY\S14P21E202\docker-compose.local.yml up -d` -> success
- `docker compose -f C:\Users\SSAFY\S14P21E202\docker-compose.local.yml ps -a` -> backend, frontend, node, postgres, rabbitmq, redis healthy; `jc-cadvisor-local` running
- `http://localhost:8080/actuator/health` -> backend health endpoint reachable
- `http://localhost:13000/` -> frontend returned HTTP 200
- `http://localhost:8088/metrics` -> cAdvisor metrics endpoint reachable

## Remaining Risks

- Redis TTL is fixed at 24 hours. If a client retries after TTL expiry but before the business process is fully reconciled, the same request can still be re-submitted.
- The duplicate-claim fast path returns cached data based on the current DB/read-model state. If DB synchronization lags behind Redis TTL usage, response metadata can momentarily differ from the original submission moment.
