# 지갑 활동 조회 과부하 제어 및 읽기 재시도 계획

> 작성일: 2026-04-02
> 기준 문서: `perf/docs/read_improvement.md`, `docs/records/prompt-template.md`
> 대상: `BE-ssatto`, `FE-ssatto`

## Read first

- `docs/records/architecture.md`
- `docs/reviews/fe-be-api.md`
- `docs/reviews/monitoring.md`
- `BE-ssatto/CLAUDE.md`
- `FE-ssatto/CLAUDE.md`
- `perf/docs/read_improvement.md`

## Task

`GET /v1/wallet/{address}/activities` 읽기 경로에 대해 다음을 구현한다.

1. 백엔드 fail-fast / backpressure
2. 읽기 API 한정 클라이언트 지수 백오프 2회 재시도

제약:

- 이번 작업에서는 백엔드 2대 수평 확장, nginx 로드밸런싱, DB 레플리카는 구현하지 않는다.
- 적용 범위는 우선 `GET /v1/wallet/{address}/activities` 경로에 한정한다.
- 쓰기 API 자동 재시도는 추가하지 않는다.

## Before coding

### 영향받는 파일 / 레이어

- Backend
  - `global/exception`: 과부하 거절 예외 및 응답 헤더 처리
  - `domain/wallet/controller|service`: 활동 조회 진입 전 fail-fast 가드 적용
  - `application-*.yml`: 과부하 제어 설정 추가
- Frontend
  - `src/lib/api.ts`: GET 호출 재시도 기반 유틸 추가 여부 검토
  - `src/services/walletService.ts`: 활동 조회 재시도 적용
  - `src/hooks/useWalletActivities.ts`: AbortSignal 전달
- Test
  - Backend exception / controller / guard 단위 테스트
  - Frontend retry 유틸 / wallet service 테스트

### 가정 및 모호한 점

- 현재 서버 포화 대응은 `429`까지 구현하지 않고, 우선 **서버 포화형 `503 Service Unavailable`** 만 구현한다.
- `Retry-After`는 클라이언트 즉시 재시도를 막기 위한 최소 계약으로 사용한다.
- 과부하 판단은 현재 병목이 Hikari active/pending 대기와 직접 연결되어 있으므로, **Hikari pool 상태 기반**으로 시작한다.
- k6 본 부하 측정 시나리오는 여전히 재시도 없이 유지하고, 이번 FE 재시도는 실제 사용자 경로 보완용으로 본다.

## Goal

- 과부하 구간에서 timeout 대신 빠른 `503`으로 요청을 거절해 tail latency 붕괴를 줄인다.
- 읽기 API 사용자에 한해 즉시 재시도 대신 지수 백오프 + jitter 기반 최대 2회 재시도로 UX를 완화한다.
- 현재 테스트/운영 판단에 필요한 최소 관측 지점을 남긴다.

## Scope

- 포함
  - `/v1/wallet/{address}/activities` 서버 측 fail-fast 가드
  - `Retry-After` 헤더 포함 503 응답
  - FE 활동 조회 요청의 429/503 대상 제한 재시도
  - 관련 설정값 외부화
  - 관련 단위 테스트
- 제외
  - nginx rate limiting
  - round robin / least_conn 설정
  - DB replica / PgBouncer / 캐시 추가
  - 다른 읽기 API로의 재시도 확장

## Reference Specs

- `perf/docs/read_improvement.md`
  - 4단계 과부하 제어
  - 5단계 읽기 API 한정 클라이언트 재시도 정책
- `docs/records/architecture.md`
  - FE polling, BE stateless 구조, Host Nginx 앞단 아키텍처
- `docs/reviews/fe-be-api.md`
  - wallet activities polling 권장 주기 10초

## Impacted Layers

### Backend

- Controller 직전 또는 Service 초입에서 Hikari 상태를 기준으로 읽기 admission control 수행
- 과부하 거절을 일반 500이 아닌 명시적 503으로 매핑
- 관측용 카운터 또는 구조화 로그 추가

### Frontend

- wallet activities polling 요청만 재시도
- AbortSignal을 보존한 상태로 재시도 중단 가능해야 함
- 재시도는 429/503만 대상으로 제한

## Failure Points

- Hikari threshold를 너무 낮게 잡으면 정상 처리량까지 과도하게 거절할 수 있음
- threshold를 너무 높게 잡으면 timeout 감소 효과가 약할 수 있음
- 재시도 구현이 AbortSignal을 무시하면 탭 전환/interval 교체 시 stale 요청이 남을 수 있음
- FE 재시도가 polling 주기와 겹치면 중복 in-flight 요청이 늘 수 있음
- `Retry-After` 계약이 있어도 FE가 이를 해석하지 않으면 동일한 폭주가 재현될 수 있음

## Implementation Steps

1. 계획 문서 작성
2. Backend
   - Hikari 기반 과부하 제어 properties 추가
   - 과부하 거절용 예외 추가
   - `GlobalExceptionHandler`에 `Retry-After` 헤더 포함 503 응답 처리 추가
   - `WalletService#getActivities(...)` 경로에 fail-fast 가드 삽입
   - 관측용 카운터 추가
3. Frontend
   - `getJson` 호출 경로에서 AbortSignal을 유지할 수 있게 정리
   - wallet activities 전용 재시도 유틸 추가
   - 지수 백오프 + jitter 최대 2회 재시도 구현
   - `useWalletActivities`에서 signal 전달
4. 테스트 추가
5. 로컬 빌드/테스트 검증
6. 결과 문서 작성

## Test Checklist

- Backend
  - 과부하 예외가 503으로 매핑되는지
  - 503 응답에 `Retry-After` 헤더가 포함되는지
  - Hikari 상태가 threshold 이하일 때는 정상 통과하는지
  - Hikari 상태가 threshold 이상일 때는 활동 조회가 즉시 거절되는지
- Frontend
  - 503 응답 시 최대 2회 재시도하는지
  - 429 응답 시 최대 2회 재시도하는지
  - 400/401/403/404 등은 재시도하지 않는지
  - AbortSignal 중단 시 재시도 루프가 멈추는지

## Observability Checklist

- 과부하 거절 횟수를 카운터로 남길 것
- 로그는 read 성공 로그를 늘리지 않고, 거절 이벤트만 warn 또는 metric 중심으로 남길 것
- `Retry-After` 값은 설정 또는 고정 정책으로 일관되게 내려갈 것

## Done Criteria

- `/v1/wallet/{address}/activities` 경로에 fail-fast / backpressure가 적용된다
- 서버 포화 시 timeout 대신 503 + `Retry-After`를 반환한다
- FE 활동 조회는 429/503에 대해서만 지수 백오프 2회 재시도한다
- 관련 테스트가 통과한다
- 구현 결과가 `docs/result/`에 한국어로 정리된다

## After implementation

- 가능하면 `docker compose --env-file .env.local -f docker-compose.local.yml up -d` 기준으로 동작 확인
- 최소 검증:
  - Backend 테스트
  - Frontend 테스트
- 결과 문서 작성:
  - `docs/result/wallet-read-failfast-retry-2026-04-02.md`
  - Overview
  - Changed Files
  - Tests Run
  - Failed / Unresolved
  - Next Steps
