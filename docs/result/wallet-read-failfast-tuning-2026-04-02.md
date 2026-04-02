# wallet-read-failfast-tuning-2026-04-02

## Overview

기존 fail-fast 적용 결과에서 `503` 비율이 과도하게 높게 나타난 원인을 줄이기 위해 admission control 기준을 완화했다.

이번 조정의 목적은 다음 두 가지다.

1. `pending >= 1` 즉시 거절을 제거하고 실제 포화 구간에서만 gate를 연다.
2. gate flapping을 줄이기 위해 open/close hysteresis와 최소 open 유지 시간을 도입한다.

추가로 k6 비교 기준을 `http_req_failed` 중심에서 아래 4축으로 변경했다.

- 성공 `200` throughput
- 성공 요청 `p95`
- controlled reject `503` 비율
- timeout 비율

## Changed Files

- `docs/plans/wallet-read-failfast-tuning-2026-04-02.md`
  - 튜닝 계획 문서 추가
- `BE-ssatto/src/main/java/ssatto/BE_ssatto/domain/wallet/config/WalletActivitiesOverloadProperties.java`
  - open/close threshold, cooldown 설정 추가
- `BE-ssatto/src/main/java/ssatto/BE_ssatto/domain/wallet/service/WalletActivitiesReadGuard.java`
  - 상태 기반 gate와 hysteresis/cooldown 로직 구현
- `BE-ssatto/src/main/resources/application.yml`
  - 새로운 overload 기본값 반영
- `BE-ssatto/src/test/java/ssatto/BE_ssatto/domain/wallet/service/WalletActivitiesReadGuardTest.java`
  - cooldown 이후 recovery 시 gate 해제 테스트 추가
- `perf/k6/probe_db_read_3000_4500_mid.js`
  - success duration, controlled reject, timeout 분리 측정
- `perf/docs/read_improvement.md`
  - 비교 기준과 FE retry 분리 원칙 문서 반영

## Effective Defaults

- `wallet.activities.overload.active-threshold-ratio = 1.0`
- `wallet.activities.overload.pending-threshold = 100`
- `wallet.activities.overload.close-active-threshold-ratio = 0.85`
- `wallet.activities.overload.close-pending-threshold = 20`
- `wallet.activities.overload.min-open-millis = 1000`
- `wallet.activities.overload.retry-after-seconds = 1`

## Tests Run

### Backend

```bash
cd BE-ssatto
./gradlew test --tests 'ssatto.BE_ssatto.domain.wallet.service.WalletActivitiesReadGuardTest' --tests 'ssatto.BE_ssatto.global.exception.GlobalExceptionHandlerTest' --tests 'ssatto.BE_ssatto.domain.wallet.service.WalletServiceTest'
```

결과:

- 통과

### Frontend retry unit test

```bash
cd FE-ssatto
npm test -- src/services/walletService.test.ts
```

결과:

- 통과

## Remaining Risks

- `pending-threshold = 100`이 여전히 공격적일 수 있다.
  - 실제 재측정에서 `503` 비율이 과도하면 `200`으로 올려 2차 비교가 필요하다.
- 현재 gate는 애플리케이션 인스턴스 단위 상태다.
  - 백엔드 2대로 확장하면 인스턴스별로 독립 동작한다.
- 기존 baseline은 새 4축 메트릭으로 직접 저장되지 않았을 수 있다.
  - 가장 안전한 비교 방법은 baseline을 같은 k6 스크립트로 재실행하는 것이다.

## Next Steps

1. EC2에서 `DB_POOL_MAX_SIZE=90`으로 runtime 조건을 baseline과 맞춘다.
2. 새 k6 스크립트로 baseline과 fail-fast tuned 버전을 같은 조건에서 다시 측정한다.
3. `503` 비율이 과도하면 `WALLET_ACTIVITIES_OVERLOAD_PENDING_THRESHOLD=200`으로 2차 튜닝한다.
4. 이후 백엔드 2대 + `round robin` 비교로 넘어간다.
