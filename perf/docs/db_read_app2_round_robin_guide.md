# DB Read 백엔드 2대 + Nginx Round Robin 테스트 가이드

## 1. 목적

`GET /v1/wallet/{address}/activities` 부하 테스트를 **백엔드 2대 + nginx round robin** 구조로 재실행하기 위한 절차를 정리한다.

이번 단계의 목표는 다음과 같다.

- 단일 인스턴스 대비 성공 처리량이 실제로 증가하는지 확인
- 성공 요청 `p95`가 유지되거나 개선되는지 확인
- `503` 비율이 낮아지는지 확인
- Hikari pending과 active saturation이 완화되는지 확인

## 2. 권장 테스트 방식

이번 round robin 테스트는 **host nginx를 직접 수정하지 않고**, `dev-net` 위에 임시 nginx 컨테이너를 띄우는 방식으로 진행한다.

이 방식을 권장하는 이유:

- 기존 운영/dev host nginx 설정과 충돌하지 않음
- k6 컨테이너가 같은 `dev-net` 안에서 바로 nginx 컨테이너를 호출 가능
- 테스트 종료 후 컨테이너만 제거하면 원복 가능

테스트 토폴로지는 아래와 같다.

```text
k6 (dev-net)
  -> jc-nginx-rr-dev (nginx round robin)
    -> jc-spring-dev-a
    -> jc-spring-dev-b
      -> shared PostgreSQL / Redis / RabbitMQ / Node
```

## 3. 측정 기준

이번 단계에서도 비교 기준은 아래 4축을 유지한다.

- 성공 `200` 처리량
- 성공 요청 `p95`
- controlled reject `503` 비율
- timeout 비율

## 4. 사전 조건

- EC2에 `dev-net`, `monitoring-net`이 이미 존재해야 한다
- `jc-postgresql-dev`, `jc-redis-dev`, `jc-rabbitmq-dev`, `jc-node-dev`가 떠 있어야 한다
- 최신 `develop` 코드가 `~/deploy-repo`에 반영되어 있어야 한다
- `~/app/env/.env.dev`가 존재해야 한다
- Jenkins 없이 **수동 배포**로 진행한다

## 5. 저장소에 포함된 테스트 자산

이번 작업으로 아래 파일을 저장소에 추가했다.

- `perf/nginx/db-read-app2-round-robin.conf.template`
  - round robin upstream 템플릿
- `scripts/start-db-read-app2-rr.sh`
  - backend 2대 + nginx rr 테스트 스택 시작 스크립트
- `scripts/stop-db-read-app2-rr.sh`
  - 테스트 스택 정리 스크립트

## 6. 코드 반영 방식

Jenkins가 꺼져 있으므로 아래 방식으로 반영한다.

1. 로컬에서 코드 변경 commit / push
2. EC2에서 `git pull origin develop`
3. EC2에서 시작 스크립트 실행

## 7. 시작 스크립트 사용

```bash
cd ~/deploy-repo
git pull origin develop
bash scripts/start-db-read-app2-rr.sh
```

기본값:

- `jc-spring-dev-a`: `127.0.0.1:8091`
- `jc-spring-dev-b`: `127.0.0.1:8092`
- `jc-nginx-rr-dev`: `127.0.0.1:8093`
- overload 2차 튜닝값 유지:
  - `pending-threshold = 1200`
  - `close-pending-threshold = 200`

환경변수를 바꿔 테스트하려면 스크립트 실행 전에 export 한다. 예:

```bash
export OVERLOAD_PENDING_THRESHOLD=1500
export OVERLOAD_CLOSE_PENDING_THRESHOLD=300
bash scripts/start-db-read-app2-rr.sh
```

## 8. 기동 확인

시작 스크립트는 내부적으로 아래를 수행한다.

- 기존 `jc-spring-dev`, `jc-spring-dev-a`, `jc-spring-dev-b`, `jc-nginx-rr-dev` 정리
- backend 이미지 빌드
- nginx 설정 템플릿 렌더링
- backend A/B 기동
- `/actuator/health` 대기
- nginx rr 기동 및 설정 검증

수동 확인:

```bash
curl -sf http://127.0.0.1:8091/actuator/health
curl -sf http://127.0.0.1:8092/actuator/health
curl -i http://127.0.0.1:8093/healthz
docker ps --format 'table {{.Names}}\t{{.Status}}\t{{.Ports}}' | grep -E 'jc-spring-dev-a|jc-spring-dev-b|jc-nginx-rr-dev'
```

## 9. 토큰 재발급

긴 성능 테스트 전에는 토큰을 반드시 다시 발급한다.

```bash
cd ~/deploy-repo
source venv/bin/activate

python3 perf/setup/refresh_tokens.py \
  --base-url http://localhost:8093 \
  --fixture perf/fixtures/test-wallets.json
```

## 10. 샘플 1건 200 확인

```bash
cd ~/deploy-repo

ADDR=$(jq -r '.[0].address' perf/fixtures/test-wallets.json)
TOKEN=$(jq -r '.[0].accessToken' perf/fixtures/test-wallets.json)

curl -i \
  -H "Authorization: Bearer $TOKEN" \
  "http://127.0.0.1:8093/v1/wallet/$ADDR/activities?size=20"
```

여기서 반드시 `HTTP/1.1 200`을 확인한 뒤 진행한다.

## 11. 리소스 관찰

별도 터미널에서:

```bash
watch -n 2 'docker stats --no-stream jc-spring-dev-a jc-spring-dev-b jc-nginx-rr-dev jc-postgresql-dev'
```

Grafana에서는 아래 패널을 함께 본다.

- `Wallet Activities Overload Reject Rate`
- `Wallet Activities Success p95`
- `DB Read Response Rate by Status`
- `HikariCP Active vs Max`
- `HikariCP Pending Connections`
- `Container CPU Usage`
- `HTTP Request Throughput`

## 12. k6 실행

k6는 nginx 컨테이너를 직접 때린다.

```bash
cd ~/deploy-repo

docker run --rm -i \
  --user "$(id -u):$(id -g)" \
  -v "$(pwd)/perf:/perf" \
  --network dev-net \
  -e BASE_URL=http://jc-nginx-rr-dev \
  grafana/k6 run \
  --out json=/perf/results/probe_db_read_3000_4500_mid_app2_rr_$(date +%Y%m%d_%H%M%S).json \
  /perf/k6/probe_db_read_3000_4500_mid.js
```

## 13. 결과 해석 기준

비교 기준:

- 성공 `200` 처리량이 overload 2차보다 증가하는가
- 성공 요청 `p95`가 유지되거나 추가 개선되는가
- controlled reject `503` 비율이 감소하는가
- timeout 비율이 계속 낮게 유지되는가

좋은 결과의 예:

- 성공 처리량 증가
- `503` 비율 감소
- 성공 `p95`는 `2s` 내외 유지
- 각 인스턴스의 Hikari active / pending이 한 대일 때보다 완화

## 14. 비교 기준선

이번 단계는 아래와 비교한다.

- baseline: 단일 인스턴스, overload off
- overload 2차: 단일 인스턴스, overload on (`pending-threshold=1200`)
- app2+rr: 백엔드 2대, overload on, nginx round robin

## 15. 테스트 종료 후 정리

### 15.1 테스트 컨테이너 정리

```bash
bash scripts/stop-db-read-app2-rr.sh
```

### 15.2 단일 인스턴스 복귀 예시

```bash
docker run -d \
  --name jc-spring-dev \
  --network dev-net \
  --env-file ~/app/env/.env.dev \
  -e SPRING_PROFILES_ACTIVE=dev \
  -e DB_URL=jdbc:postgresql://jc-postgresql-dev:5432/jackpotchain_dev \
  -e REDIS_HOST=jc-redis-dev \
  -e REDIS_PORT=6379 \
  -e RABBITMQ_HOST=jc-rabbitmq-dev \
  -e RABBITMQ_PORT=5672 \
  -e JACKPOTCHAIN_RPC_URL=http://jc-node-dev:8776 \
  -e JAVA_OPTS="-Xms1g -Xmx4g -XX:+UseContainerSupport" \
  -e DB_POOL_MAX_SIZE=90 \
  -e DB_POOL_MIN_IDLE=10 \
  -e WALLET_ACTIVITIES_OVERLOAD_ENABLED=true \
  -e WALLET_ACTIVITIES_OVERLOAD_ACTIVE_THRESHOLD_RATIO=1.0 \
  -e WALLET_ACTIVITIES_OVERLOAD_PENDING_THRESHOLD=1200 \
  -e WALLET_ACTIVITIES_OVERLOAD_CLOSE_ACTIVE_THRESHOLD_RATIO=0.85 \
  -e WALLET_ACTIVITIES_OVERLOAD_CLOSE_PENDING_THRESHOLD=200 \
  -e WALLET_ACTIVITIES_OVERLOAD_MIN_OPEN_MILLIS=1000 \
  -e WALLET_ACTIVITIES_OVERLOAD_RETRY_AFTER_SECONDS=1 \
  -p 127.0.0.1:8091:8080 \
  --memory 8g \
  --restart unless-stopped \
  jooyoonjang/jackpotchain-be:perf-test

docker network connect monitoring-net jc-spring-dev
```

## 16. 주의사항

- 이번 가이드는 **테스트용 임시 nginx** 기준이다
- 운영 host nginx 설정과는 분리되어 있다
- round robin 비교가 끝난 뒤 `least_conn` 비교도 같은 방식으로 가능하다
- `least_conn`을 보려면 `perf/nginx/db-read-app2-round-robin.conf.template`의 upstream 블록에 `least_conn;`만 추가하면 된다
