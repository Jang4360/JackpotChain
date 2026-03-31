# cAdvisor → Prometheus scrape job 추가 (local / dev / prod)

> 작성일: 2026-03-31
> 대상: `monitoring/prometheus/prometheus.yml`, `docker-compose.local.yml`, `docker-compose.dev.yml`, `docker-compose.monitoring.yml`
> 기준: `docker-compose.monitoring.yml`, `docker-compose.dev.yml`, `docker-compose.local.yml`, `monitoring/prometheus/prometheus.yml`

---

## Read first

```
Read first:
- docs/reviews/monitoring.md          ← 모니터링 설계 기준, 메트릭 정책
- docs/records/architecture.md        ← 전체 시스템 구성, 네트워크 확인
```

---

## Goal

cAdvisor가 수집한 컨테이너 리소스 메트릭(CPU, 메모리, 네트워크, I/O)을 Prometheus가 scrape하도록 연결한다.

### 현재 상태

| 환경 | 파일 | cAdvisor 컨테이너 | Prometheus scrape job |
|------|------|------------------|-----------------------|
| **prod** | `docker-compose.monitoring.yml` | ✅ 정의됨 (`jc-cadvisor`, `monitoring-net`) | ❌ **없음** |
| **dev** | `docker-compose.dev.yml` | ❌ **없음** | ❌ **없음** |
| **local** | `docker-compose.local.yml` | ❌ **없음** | ❌ **없음** (Prometheus 없음) |

> **네트워크 구조**:
> - dev/prod의 `spring`, `node` 컨테이너는 이미 `monitoring-net`에 연결되어 있음
> - `docker-compose.monitoring.yml`의 Prometheus/Grafana/cAdvisor는 `monitoring-net` external network 사용
> - cAdvisor는 호스트 Docker 소켓을 통해 **모든 컨테이너**의 리소스를 수집 — 환경별로 1개씩 필요

---

## Scope

| 파일 | 변경 내용 |
|------|----------|
| `monitoring/prometheus/prometheus.yml` | `cadvisor` (prod), `cadvisor-dev` scrape job 추가 |
| `docker-compose.monitoring.yml` | 기존 cAdvisor에 `privileged: true`, `command` 옵션 추가 |
| `docker-compose.dev.yml` | cAdvisor 서비스 신규 추가 (`monitoring-net` 연결) |
| `docker-compose.local.yml` | cAdvisor 서비스 신규 추가 (로컬 확인용) |

- FE, BE, blockchain 코드 변경 없음
- `docker-compose.prod.yml`은 cAdvisor 없음 — monitoring.yml에서 중앙 관리

---

## 아키텍처 이해

```
[prod 환경]
docker-compose.monitoring.yml (monitoring-net)
    ├─ jc-cadvisor  → :8080 (내부), :8088 (외부)     ← 이미 있음
    │    └─ /metrics → 호스트의 모든 컨테이너 메트릭 수집
    └─ jc-prometheus → prometheus.yml 로드
         ├─ scrape: jc-cadvisor:8080/metrics          ← 추가 필요 (prod)
         └─ scrape: jc-cadvisor-dev:8080/metrics      ← 추가 필요 (dev)

[dev 환경]
docker-compose.dev.yml (dev-net + monitoring-net)
    ├─ spring-dev, jc-node-dev → monitoring-net 연결됨
    └─ jc-cadvisor-dev                                ← 신규 추가 필요
         └─ monitoring-net 연결 → Prometheus가 scrape 가능

[local 환경]
docker-compose.local.yml (local-net)
    └─ jc-cadvisor-local                              ← 신규 추가 필요
         └─ :8088 포트로 UI 직접 확인
```

cAdvisor는 Docker 소켓(`/var/run/docker.sock`)과 cgroup(`/sys`)에 접근해
**동일 호스트에서 실행 중인 모든 컨테이너**의 CPU·메모리·네트워크·디스크 I/O를 `/metrics` 엔드포인트로 노출한다.
Prometheus가 이 엔드포인트를 주기적으로 scrape하면 Grafana에서 시각화 가능하다.

> **중요**: cAdvisor는 호스트 단위로 동작한다. prod 서버와 dev 서버가 다른 호스트라면 각각 1개씩 필요하다.
> dev와 prod가 **같은 서버**에서 실행 중이면 cAdvisor 1개로 모든 컨테이너를 커버할 수 있다.

---

## Failure Points

| 실패 지점 | 증상 | 대응 |
|----------|------|------|
| 네트워크 분리 (cAdvisor가 다른 network에 있음) | `connection refused` | 같은 `monitoring-net`에 있으므로 컨테이너 이름으로 접근 가능 |
| cAdvisor 컨테이너 이름 오타 | scrape 실패, `up=0` | `docker ps`로 이름 확인 후 `jc-cadvisor:8080` 명시 |
| local 환경에서 Docker 소켓 마운트 불가 (권한) | cAdvisor 시작 실패 | `privileged: true` 추가 또는 소켓 권한 확인 |
| cAdvisor 메트릭 수가 많아 Prometheus 부하 | 메모리 증가 | `--housekeeping_interval=30s` 플래그로 수집 주기 완화 |

---

## Implementation Steps

### Step 1 — `prometheus.yml`에 cAdvisor scrape job 추가

cAdvisor는 prod(monitoring.yml에 포함)와 dev(dev.yml에 포함, Step 3) 각각 1개씩 등록한다.
같은 `monitoring-net`에 있으므로 컨테이너 이름으로 접근한다.

```yaml
# monitoring/prometheus/prometheus.yml (기존 spring job 아래에 추가)

  # cAdvisor — prod 서버 컨테이너 리소스 메트릭 (CPU, 메모리, 네트워크, I/O)
  - job_name: 'cadvisor'
    scrape_interval: 30s          # 기본 15s보다 완화 — 메트릭 수가 많으므로
    static_configs:
      - targets: ['jc-cadvisor:8080']
        labels:
          env: prod

  # cAdvisor — dev 서버 컨테이너 리소스 메트릭
  - job_name: 'cadvisor-dev'
    scrape_interval: 30s
    static_configs:
      - targets: ['jc-cadvisor-dev:8080']
        labels:
          env: dev
```

> **포트**: cAdvisor는 컨테이너 내부 `:8080`을 사용한다. 외부 노출 포트 8088이 아닌 컨테이너 이름 + 내부 포트로 접근해야 한다.
> `jc-cadvisor:8080` — prod cAdvisor (monitoring-net 내)
> `jc-cadvisor-dev:8080` — dev cAdvisor (monitoring-net 내)
>
> **dev/prod가 같은 호스트인 경우**: cAdvisor 1개(`jc-cadvisor`)가 모든 컨테이너를 커버하므로 `cadvisor-dev` job의 target을 `jc-cadvisor:8080`으로 통일하고 label만 다르게 구분한다.

---

### Step 2 — `docker-compose.local.yml`에 cAdvisor 서비스 추가

로컬에서 컨테이너 메트릭을 UI로 직접 확인하기 위해 추가한다. local 환경에는 Prometheus가 없으므로 cAdvisor UI(`:8088`)와 `/metrics` 텍스트 출력만으로 검증한다.

```yaml
# docker-compose.local.yml 서비스 섹션 맨 아래에 추가

  cadvisor:
    image: gcr.io/cadvisor/cadvisor:latest
    container_name: jc-cadvisor-local
    restart: unless-stopped
    privileged: true                         # cgroup / 네임스페이스 접근 필요
    networks:
      - local-net
    ports:
      - "8088:8080"                          # http://localhost:8088 로 UI 확인
    volumes:
      - /:/rootfs:ro
      - /var/run:/var/run:ro
      - /sys:/sys:ro
      - /var/lib/docker:/var/lib/docker:ro
    command:
      - '--housekeeping_interval=30s'        # 기본 1s → 30s 완화
      - '--docker_only=true'                 # Docker 컨테이너만 수집
```

---

### Step 3 — `docker-compose.dev.yml`에 cAdvisor 서비스 추가

dev 환경에는 cAdvisor가 없다. `monitoring-net`에 연결해야 Prometheus가 scrape할 수 있다.

```yaml
# docker-compose.dev.yml 서비스 섹션 맨 아래에 추가

  cadvisor-dev:
    image: gcr.io/cadvisor/cadvisor:latest
    container_name: jc-cadvisor-dev
    restart: unless-stopped
    privileged: true
    networks:
      - dev-net
      - monitoring-net              # Prometheus가 이 network에서 scrape
    ports:
      - "127.0.0.1:8087:8080"       # localhost에서만 접근 (보안)
    volumes:
      - /:/rootfs:ro
      - /var/run:/var/run:ro
      - /sys:/sys:ro
      - /var/lib/docker:/var/lib/docker:ro
    command:
      - '--housekeeping_interval=30s'
      - '--docker_only=true'
```

> **포트 바인딩 `127.0.0.1:8087`**: dev 서버에서 외부로 cAdvisor UI를 직접 노출하지 않는다.
> Prometheus → `jc-cadvisor-dev:8080` (내부), 운영자 접근 → SSH 터널 사용.

---

### Step 4 — `docker-compose.monitoring.yml` cAdvisor 설정 보완

기존 cAdvisor 정의에 `privileged: true`와 `command` 옵션을 추가한다.

```yaml
# docker-compose.monitoring.yml 변경

  cadvisor:
    image: gcr.io/cadvisor/cadvisor:latest
    container_name: jc-cadvisor
    restart: unless-stopped
    privileged: true                         # 신규 추가
    networks:
      - monitoring-net
    ports:
      - "127.0.0.1:8088:8080"               # localhost만 노출 (보안 강화)
    volumes:
      - /:/rootfs:ro
      - /var/run:/var/run:ro
      - /sys:/sys:ro
      - /var/lib/docker:/var/lib/docker:ro
    command:                                 # 신규 추가
      - '--housekeeping_interval=30s'
      - '--docker_only=true'
```

---

## Test Checklist

### 환경별 cAdvisor 기동 확인

**[local] cAdvisor 기동 확인**
```bash
docker compose --env-file .env.local -f docker-compose.local.yml up -d
docker ps | grep cadvisor
```
1. `jc-cadvisor-local` RUNNING 확인
2. `http://localhost:8088` → cAdvisor UI 접근 확인
3. `http://localhost:8088/metrics` → Prometheus 포맷 메트릭 출력 확인

**[dev] cAdvisor 기동 및 Prometheus 연결 확인**
```bash
docker compose -f docker-compose.dev.yml up -d
docker ps | grep cadvisor-dev
```
1. `jc-cadvisor-dev` RUNNING + `monitoring-net` 연결 확인
2. `http://localhost:9090/targets` → `cadvisor-dev` job `UP` 상태 확인

**[prod] cAdvisor 및 Prometheus scrape 확인**
```bash
docker compose -f docker-compose.monitoring.yml up -d
docker ps | grep cadvisor
```
1. `jc-cadvisor` RUNNING 확인 (`privileged`, `command` 옵션 포함 여부 확인)
2. `http://localhost:9090/targets` → `cadvisor` job `UP` 상태 확인

---

### 주요 메트릭 존재 확인

`http://localhost:8088/metrics` 또는 Prometheus 쿼리로 아래 메트릭 존재 확인:

| 메트릭 | 의미 |
|--------|------|
| `container_cpu_usage_seconds_total` | 컨테이너 CPU 사용량 |
| `container_memory_usage_bytes` | 컨테이너 메모리 사용량 |
| `container_network_receive_bytes_total` | 네트워크 수신 바이트 |
| `container_network_transmit_bytes_total` | 네트워크 송신 바이트 |
| `container_fs_reads_bytes_total` | 디스크 읽기 |

### Prometheus PromQL 검증

```promql
# 환경별 컨테이너 메모리 사용량
container_memory_usage_bytes{name=~"jc-.*"}

# 환경별 CPU 사용률
rate(container_cpu_usage_seconds_total{name=~"jc-.*"}[1m])

# dev 환경만 필터
container_memory_usage_bytes{name=~"jc-.*", job="cadvisor-dev"}
```

### Grafana 대시보드 확인

1. `http://localhost:3002` Grafana 접속
2. Dashboards → Import → ID `14282` (cAdvisor 공식 대시보드)
3. **Data Source** 선택 후 `env` label로 dev/prod 필터링 확인
4. 컨테이너별 CPU, 메모리, 네트워크 차트 표시 확인

---

## Observability Checklist

- [ ] `[local]` `http://localhost:8088/metrics` — cAdvisor 메트릭 엔드포인트 접근 가능
- [ ] `[dev]` `http://localhost:9090/targets` — `cadvisor-dev` job `UP`
- [ ] `[prod]` `http://localhost:9090/targets` — `cadvisor` job `UP`
- [ ] `container_memory_usage_bytes{name=~"jc-.*"}` — 두 job 모두에서 결과 반환
- [ ] `env` label로 dev/prod 구분 가능
- [ ] Grafana 대시보드 ID `14282` 정상 표시, env label 필터 동작

---

## Done Criteria

- [ ] `monitoring/prometheus/prometheus.yml` — `cadvisor` (prod), `cadvisor-dev` (dev) scrape job 추가
- [ ] `docker-compose.local.yml` — cAdvisor 서비스 추가 (`privileged: true`, `command` 포함)
- [ ] `docker-compose.dev.yml` — cAdvisor 서비스 추가 (`monitoring-net` 연결, `privileged: true` 포함)
- [ ] `docker-compose.monitoring.yml` — 기존 cAdvisor에 `privileged: true`, `command` 추가
- [ ] local cAdvisor UI(`http://localhost:8088`) 접근 확인
- [ ] Prometheus `cadvisor` job `UP` (prod), `cadvisor-dev` job `UP` (dev) 확인

---

## After implementation

`docker-compose.local.yml`을 실행해서 테스트 검증한다:

```bash
# 1단계: local 환경 검증
docker compose --env-file .env.local -f docker-compose.local.yml up -d
```

검증 순서:
1. `docker ps` → `jc-cadvisor-local` RUNNING 확인
2. `http://localhost:8088` → cAdvisor UI 접근
3. `http://localhost:8088/metrics` → `container_cpu_usage_seconds_total`, `container_memory_usage_bytes` 존재 확인

```bash
# 2단계: dev 환경 + monitoring 스택 검증 (EC2 서버에서)
docker compose -f docker-compose.dev.yml up -d
docker compose -f docker-compose.monitoring.yml up -d
```

4. `http://localhost:9090/targets` → `cadvisor` (prod), `cadvisor-dev` (dev) 모두 `UP` 확인
5. PromQL `container_memory_usage_bytes{name=~"jc-.*"}` → dev/prod 컨테이너별 결과 반환 확인
6. Grafana 대시보드 ID `14282` Import → env label 필터 정상 동작 확인
