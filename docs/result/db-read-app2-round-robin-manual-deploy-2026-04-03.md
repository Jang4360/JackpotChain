# db-read-app2-round-robin-manual-deploy-2026-04-03

## Overview

Jenkins 없이 `git pull origin develop` 기반 수동 배포로 DB Read 성능 테스트를 반복할 수 있도록, 백엔드 2대 + nginx round robin 테스트 자산을 저장소에 추가했다.

목표는 EC2에서 매번 긴 `docker run` 명령을 수동으로 조합하지 않고, 동일한 절차로 다음을 재현 가능하게 만드는 것이다.

- backend 2대 기동
- 테스트용 nginx round robin 기동
- k6 대상 엔드포인트 제공
- 테스트 종료 후 정리

## Changed Files

- `docs/plans/db-read-app2-round-robin-manual-deploy-2026-04-03.md`
  - 이번 작업 계획 문서 추가
- `perf/nginx/db-read-app2-round-robin.conf.template`
  - round robin upstream 템플릿 추가
- `scripts/start-db-read-app2-rr.sh`
  - backend 2대 + nginx rr 테스트 스택 시작 스크립트 추가
- `scripts/stop-db-read-app2-rr.sh`
  - 테스트 스택 정리 스크립트 추가
- `perf/docs/db_read_app2_round_robin_guide.md`
  - 수동 배포 + 스크립트 사용 기준으로 가이드 갱신

## Tests Run

### Shell syntax

```bash
bash -n scripts/start-db-read-app2-rr.sh
bash -n scripts/stop-db-read-app2-rr.sh
```

결과:

- 통과

## Failed / Unresolved

- 현재 작업 환경에서는 Docker 실기동 검증을 수행하지 못했다.
  - 따라서 실제 EC2에서 `bash scripts/start-db-read-app2-rr.sh` 실행 검증이 추가로 필요하다.
- `perf/docs/db_read_phase_comparison.md`, `perf/docs/db_read_app2_round_robin_guide.md`는 아직 새로 추가된 문서 상태다.
  - 로컬에서 commit/push 후 EC2에서 `git pull`해야 반영된다.

## Next Steps

1. 로컬에서 변경 파일 commit / push
2. EC2에서 `git pull origin develop`
3. `bash scripts/start-db-read-app2-rr.sh`로 테스트 스택 기동
4. 토큰 재발급 후 k6 실행
5. 결과를 `perf/docs/db_read_phase_comparison.md`에 Phase 2로 추가
