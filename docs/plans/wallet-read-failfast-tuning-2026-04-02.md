# 지갑 활동 조회 fail-fast 튜닝 계획

> 작성일: 2026-04-02
> 기준 문서: `perf/docs/read_improvement.md`
> 대상: `BE-ssatto`, `perf/k6`

## Read first

- `docs/records/architecture.md`
- `BE-ssatto/CLAUDE.md`
- `docs/reviews/monitoring.md`
- `perf/docs/db_read_analysis.md`
- `perf/docs/read_improvement.md`

## Goal

- 과도한 503 폭주를 줄이기 위해 overload guard를 완화한다.
- gate flapping을 줄이기 위해 hysteresis와 cooldown을 도입한다.
- fail-fast 도입 전후를 더 정확히 비교할 수 있도록 k6 비교 기준을 변경한다.

## Scope

- `WalletActivitiesReadGuard` 상태 기반 gate 로직 튜닝
- `wallet.activities.overload.*` 설정 확장
- `probe_db_read_3000_4500_mid.js` 측정 기준 변경
- 관련 테스트 보강

## Reference Specs

- open 조건: `active == max` and `pending >= 100`
- close 조건: `active <= 0.85 * max` and `pending <= 20`
- open 시 최소 1초 유지
- 비교 기준:
  - 성공 200 throughput
  - 성공 요청 p95
  - controlled reject 503 비율
  - timeout 비율

## Impacted Layers

- Backend read admission control
- Perf k6 scenario / threshold / summary metrics

## Failure Points

- close 조건이 너무 느슨하면 timeout이 다시 증가할 수 있음
- close 조건이 너무 엄격하면 503 유지 시간이 길어질 수 있음
- k6 지표 변경 후 기존 수치와 직접 비교가 어려울 수 있음

## Implementation Steps

1. overload properties 확장
2. guard에 open/close/cooldown 상태 추가
3. guard 단위 테스트에 hysteresis 시나리오 추가
4. k6 메트릭을 새 기준으로 교체
5. 문서 업데이트

## Test Checklist

- overload 조건에서 gate open
- cooldown 중 연속 reject
- cooldown 이후 recovery 조건 만족 시 gate close
- k6 스크립트 문법 오류 없음

## Observability Checklist

- 503 reject 카운터 유지
- timeout 비율과 controlled reject 비율을 분리 관찰

## Done Criteria

- overload guard가 `pending >= 1` 즉시 거절 방식이 아니어야 함
- hysteresis/cooldown이 코드와 설정에 반영되어야 함
- k6 비교 기준이 새 4축으로 바뀌어야 함
