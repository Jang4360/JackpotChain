# DB Read 백엔드 2대 + Round Robin 수동 배포 계획

## Read first

- `docs/records/architecture.md`
- `nginx/CLAUDE.md`
- `docs/records/prompt-template.md`
- `perf/docs/db_read_phase_comparison.md`
- `perf/docs/db_read_app2_round_robin_guide.md`

## Goal

- Jenkins 없이 `git pull origin develop` 기반 수동 배포로 백엔드 2대 + nginx round robin 테스트를 재현 가능하게 만든다.

## Scope

- 테스트용 nginx round robin 템플릿 추가
- EC2에서 바로 사용할 수 있는 시작/정리 스크립트 추가
- 성능 테스트 가이드를 스크립트 기준으로 갱신

## Reference Specs

- backend 2대 (`jc-spring-dev-a`, `jc-spring-dev-b`)
- nginx round robin (`jc-nginx-rr-dev`)
- overload 2차 튜닝값 유지
- 수동 배포 전제: 로컬 commit/push 후 EC2 `git pull origin develop`

## Impacted Layers

- `perf/nginx` 테스트 자산
- `scripts` 수동 배포/정리 스크립트
- `perf/docs` 실행 가이드

## Failure Points

- env 파일 경로가 다르면 스크립트가 실패할 수 있음
- nginx 템플릿 렌더링 경로가 잘못되면 컨테이너 기동이 실패할 수 있음
- 기존 단일 인스턴스 컨테이너와 포트 충돌 가능성

## Implementation Steps

1. nginx round robin 템플릿 추가
2. app2 + rr 시작 스크립트 추가
3. app2 + rr 정리 스크립트 추가
4. 가이드 문서 갱신
5. shell 문법 검증

## Test Checklist

- `bash -n`으로 새 스크립트 문법 검증
- 템플릿 치환 로직 검토
- 문서와 스크립트 인자/환경변수 이름 일치 확인

## Observability Checklist

- nginx, backend A/B, postgres를 별도로 관찰 가능해야 함
- 기존 Grafana 패널로 결과 해석 가능해야 함

## Done Criteria

- EC2에서 `git pull` 후 스크립트만으로 backend 2대 + rr 구성이 가능해야 함
- 문서가 수동 배포 기준으로 정리되어 있어야 함
