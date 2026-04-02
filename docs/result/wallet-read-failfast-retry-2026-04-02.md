# wallet-read-failfast-retry-2026-04-02

## Overview

`GET /v1/wallet/{address}/activities` 경로에 대해 두 가지를 구현했다.

1. 백엔드에서 Hikari pool 상태를 기준으로 과부하를 조기 감지하고 `503 Service Unavailable + Retry-After`로 빠르게 거절
2. 프론트엔드에서 해당 읽기 API에 한해 `429/503` 응답 시 지수 백오프 + jitter 기반 최대 2회 재시도

목표는 timeout 기반 실패를 줄이고, 읽기 UX를 제한적으로 보완하는 것이다.

## Changed Files

- `docs/plans/wallet-read-failfast-retry-2026-04-02.md`
  - 이번 작업의 계획 문서 작성
- `BE-ssatto/src/main/java/ssatto/BE_ssatto/domain/wallet/config/WalletActivitiesOverloadProperties.java`
  - 과부하 제어 threshold와 `Retry-After` 값을 외부 설정으로 관리
- `BE-ssatto/src/main/java/ssatto/BE_ssatto/domain/wallet/exception/WalletActivitiesOverloadedException.java`
  - 활동 조회 과부하 거절용 예외 추가
- `BE-ssatto/src/main/java/ssatto/BE_ssatto/domain/wallet/service/WalletActivitiesReadGuard.java`
  - Hikari active/pending 상태 기반 fail-fast guard 추가
- `BE-ssatto/src/main/java/ssatto/BE_ssatto/domain/wallet/service/WalletService.java`
  - 활동 조회 진입 시 overload guard 적용
- `BE-ssatto/src/main/java/ssatto/BE_ssatto/global/exception/GlobalExceptionHandler.java`
  - 과부하 거절 예외를 `503 + Retry-After`로 매핑
- `BE-ssatto/src/main/resources/application.yml`
  - 지갑 활동 조회 overload 설정 기본값 추가
- `BE-ssatto/src/test/java/ssatto/BE_ssatto/domain/wallet/service/WalletActivitiesReadGuardTest.java`
  - guard의 reject / allow 동작 테스트 추가
- `BE-ssatto/src/test/java/ssatto/BE_ssatto/global/exception/GlobalExceptionHandlerTest.java`
  - `Retry-After` 헤더 포함 503 응답 테스트 추가
- `BE-ssatto/src/test/java/ssatto/BE_ssatto/domain/wallet/service/WalletServiceTest.java`
  - guard 호출 검증으로 테스트 보정
- `FE-ssatto/src/lib/api.ts`
  - `ApiError`에 `retryAfterSeconds` 파싱 정보 추가
- `FE-ssatto/src/services/walletService.ts`
  - activities 전용 재시도 루프 구현
- `FE-ssatto/src/hooks/useWalletActivities.ts`
  - polling query의 `AbortSignal`을 activities 요청에 전달
- `FE-ssatto/src/services/walletService.test.ts`
  - 503 재시도 / 400 비재시도 테스트 추가

## Tests Run

### Backend

명령:

```bash
cd BE-ssatto
./gradlew test --tests 'ssatto.BE_ssatto.global.exception.GlobalExceptionHandlerTest' --tests 'ssatto.BE_ssatto.domain.wallet.service.WalletActivitiesReadGuardTest' --tests 'ssatto.BE_ssatto.domain.wallet.service.WalletServiceTest'
```

결과:

- 통과

### Frontend

명령:

```bash
cd FE-ssatto
npm test -- src/services/walletService.test.ts
```

결과:

- 통과
- `src/services/walletService.test.ts` 2개 테스트 통과

### Frontend Build

명령:

```bash
cd FE-ssatto
npm run build
```

결과:

- 실패

핵심 에러:

- `canvas-confetti`, `recharts`, `@types/node` 해석 실패
- `InflationGame.tsx`의 기존 implicit any 에러

이번 변경 범위와 직접 관련된 에러는 아니며, FE 작업공간의 기존 build 상태 문제로 보인다.

### Docker Compose

시도 내용:

```bash
docker --version
docker compose version
```

결과:

- 현재 실행 환경에 `docker` 바이너리가 없어 `docker-compose.local.yml` 기동 검증은 수행하지 못했다.

## Failed / Unresolved

- `429 Too Many Requests` 서버 측 응답은 아직 구현하지 않았다.
  - 이번 작업은 서버 포화형 `503` fail-fast에 한정했다.
- `npm run build`는 기존 FE 의존성/타입 해석 문제로 실패한다.
  - 현재 변경분 자체의 테스트는 통과했지만, 전체 FE 빌드 그린 상태는 아니다.
- Docker가 현재 환경에 없어 Compose 기반 E2E 검증은 수행하지 못했다.

## Next Steps

1. `429`가 필요한 gateway/nginx rate limiting을 실제로 추가할지 결정
2. FE 전체 build 실패 원인(`canvas-confetti`, `recharts`, `@types/node`, implicit any`) 정리 및 복구
3. Docker 사용 가능한 환경에서 `docker-compose.local.yml`로 backend/frontend 동작 검증
4. k6 보조 시나리오에서 retry on/off를 분리해 실제 사용자 체감 개선 여부를 비교
