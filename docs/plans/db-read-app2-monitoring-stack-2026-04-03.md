# DB Read App2 Monitoring Stack (2026-04-03)

## Goal

- 기본 monitoring stack은 유지한다.
- `backend 2대 + nginx round robin` DB read 실험 때만 쓰는 별도 Prometheus/Grafana stack을 추가한다.
- 실험 종료 후 app2 stack을 정리해도 기본 monitoring은 영향을 받지 않게 한다.

## Added files

- `docker-compose.monitoring.db-read-app2.yml`
- `monitoring/prometheus/prometheus.db-read-app2.yml`
- `monitoring/grafana/provisioning-db-read-app2/datasources/datasources.yml`
- `monitoring/grafana/provisioning-db-read-app2/dashboards/dashboard.yml`
- `monitoring/grafana/dashboards-db-read-app2/db-read-app2-core.json`

## Ports

- Prometheus: `9091`
- Grafana: `3003`

## Scope

- scrape target은 `jc-spring-dev-a:8080`, `jc-spring-dev-b:8080`만 둔다.
- 기본 dashboard 대신 핵심 4개 패널만 있는 dashboard를 별도로 띄운다.
  - `Scrape Up`
  - `Hikari Pending`
  - `Hikari Acquire p95`
  - `Wallet Activities Status Rate`

## Run

```bash
cd ~/deploy-repo
git pull origin develop
docker compose -f docker-compose.monitoring.db-read-app2.yml up -d
```

## Verify

```bash
curl -s http://localhost:9091/api/v1/targets | jq '.data.activeTargets[] | {job: .labels.job, health: .health, scrapeUrl: .scrapeUrl}'
```

- `spring-dev-app2` 2개가 `up`이어야 한다.

Grafana:

- `http://<EC2>:3003`
- default id/pw: `admin/admin`

## Stop

```bash
cd ~/deploy-repo
docker compose -f docker-compose.monitoring.db-read-app2.yml down
```

## Why separate stack

- 기본 monitoring stack의 `prometheus.yml`을 실험 때문에 바꾸지 않아도 된다.
- 실험이 끝나고 단일 `jc-spring-dev`로 롤백해도 별도 app2 monitoring stack만 내리면 된다.
- scrape target DOWN 노이즈를 줄일 수 있다.
