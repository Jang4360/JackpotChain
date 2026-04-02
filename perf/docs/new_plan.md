# K6 성능 테스트 확장 계획 — DB Read / DB Write / I/O (RPC) 3종 비교

> 작성일: 2026-04-02  
> 현재 베이스라인: Phase 4 완료 (Virtual Thread + CompletableFuture + Redis Cache)  
> 1000 VU 실패율 0% 달성 상태에서 **1000 → 10000 VU** 영역의 새 한계를 탐색한다.

---

## 0. 현재 상태 요약

Phase 4까지의 개선으로 아래 결과를 달성했다.

| 시나리오 | Baseline p95 | Phase 4 p95 (1000 VU) | 실패율 |
|---|---|---|---|
| dashboard | 9,847ms | 1,007ms | **0.00%** |
| lotto_overview | 5,393ms | 1,265ms | **0.00%** |
| lotto_entries | 8,178ms | 793ms | **0.00%** |

이제 **새로운 질문**: 1000 VU를 넘어 10000 VU까지 늘렸을 때 어느 지점에서 어떤 병목이 다시 터지는가?  
그리고 DB Read / DB Write / I/O 세 API 유형이 **각각 다른 VU 임계점과 다른 병목 원인**을 보이는가?

---

## 1. 테스트 대상 API 3종

> pull 이후 반영되는 변경사항을 포함하여 기술한다.

---

### ① DB Read — `GET /v1/wallet/{address}/activities?size=20`

**k6 파일**: `perf/k6/test_db_read.js`

**내부 동작 분석**

```
WalletService.getActivities()
  ├── walletRepository.findByAddress()                    ← DB SELECT (wallet 존재 확인)
  └── walletActivityRepository.findByWalletAddress...()  ← DB SELECT (커서 페이지네이션)
      — jackpotChainRpcClient 호출 전혀 없음
```

**왜 "DB Read" 분류인가**  
`syncToTip()` 등 외부 API 호출이 **코드상 존재하지 않는다.**  
`walletActivityRepository` 조회 하나만 수행하는 완전한 순수 DB 읽기이므로,  
부하 테스트에서 관찰되는 모든 병목(레이턴시 증가, 실패 급등)이 **DB 커넥션 풀 또는 쿼리 성능** 문제임을 확신할 수 있다.

> **`GET /v1/lotto/entries`를 사용하지 않는 이유**  
> `LottoService.getEntries()`는 내부에서 `syncToTip()`을 호출하며, 이 메서드는 최대 수십 회의 RPC를 실행한다.  
> ReentrantLock으로 동시 진입을 막지만 첫 진입 VU는 RPC를 수행하므로 "순수 DB Read" 병목을 깨끗하게 격리할 수 없다.

**사전 세팅 필요 항목**

| 항목 | 확인 방법 |
|---|---|
| test-wallets.json 지갑이 DB에 등록되어 있을 것 | `SELECT COUNT(*) FROM wallet;` |
| 각 지갑에 wallet_activity 레코드가 다수 존재할 것 | `SELECT COUNT(*) FROM wallet_activity;` |
| JWT 토큰 유효 | `python3 perf/setup/refresh_tokens.py --base-url http://localhost:8091` |

---

### ② DB Write — `POST /v1/wallet`

**k6 파일**: `perf/k6/test_db_write.js`

**내부 동작 분석**

```
WalletService.createWallet()
  ├── walletAuthCrypto.isValidAddress()  ← Base58Check 검증 (로컬 연산)
  ├── walletRepository.findByAddress()   ← DB SELECT
  └── walletRepository.save(Wallet)      ← DB INSERT  (RPC 없음)
```

`grantOnboardingReward` 없이 호출하면 `jackpotChainRpcClient` 호출이 **전혀 없는** 순수 DB 쓰기다.

**⚠️ 현재 코드 이슈 — pull 이후 해소 예정**  
현재 `test_db_write.js`는 `randomString`으로 주소를 생성한다.  
이 주소는 JackpotChain의 Base58Check 형식을 따르지 않아 `isValidAddress()` 검증에서 **400 Bad Request**가 반환될 수 있다.  

pull 이후 `perf/fixtures/write-wallets.json`이 추가된다면 해당 fixture를 사용해야 한다.  
fixture가 없다면 `prepare_wallets.py`의 키페어 생성 로직을 참고하여 미리 주소를 생성해둔다.

**사전 세팅 필요 항목**

| 항목 | 방법 |
|---|---|
| pull 후 write-wallets.json 존재 여부 확인 | `ls perf/fixtures/` |
| 없으면 주소 사전 생성 | `python3 perf/setup/prepare_wallets.py` 에서 키페어 생성 부분만 활용, DB 등록은 생략 |
| 인증 불필요 | `POST /v1/wallet`은 public 엔드포인트 |

**고VU 시 DB 용량 주의**  
10000 VU × 1 req/s × 3분 = 약 180만 건의 wallet INSERT 가능.  
wallet 테이블 팽창이 다른 테스트에 영향을 줄 수 있으므로, **DB Write 테스트는 5000 VU를 상한으로 먼저 진행**하고 테스트 후 truncate 또는 DB 스냅샷 복구를 권장한다.

---

### ③ I/O (RPC) — `GET /v1/blockchain/dashboard?limit=1`

**k6 파일**: `perf/k6/test_external_io.js`

**내부 동작 분석**

```
BlockchainQueryService.getDashboard(1)
  @Cacheable("dashboard", TTL=3s)
  ├── 캐시 히트: 즉시 반환 (RPC 없음)
  └── 캐시 미스:
        ├── jackpotChainRpcClient.getBlockchainInfo()  ← RPC #1
        ├── jackpotChainRpcClient.getPeerInfo()        ← RPC #2
        ├── jackpotChainRpcClient.getMempoolTransactionCount() ← RPC #3
        └── getRecentBlocks(1) [CompletableFuture]
              ├── getBlockHash(height) ← RPC #4
              └── getBlock(hash)       ← RPC #5
```

`limit=1`이므로 캐시 미스 시 RPC 5회 (limit=10이면 23회).  
TTL이 3초이므로 **초당 VU/3 비율로 캐시 미스가 발생**한다. 1000 VU에서는 초당 ~333회 캐시 미스.

**인증 불필요**: `BlockchainController`에 `Authentication` 파라미터 없음  
**사전 세팅**: 블록체인 노드(`jc-node-dev`) 실행 중이면 됨

---

## 2. VU 1000 → 10000 단일 테스트 설계

### 핵심 질문: 단일 테스트로 다단계 VU 측정이 가능한가?

**가능하다.** k6의 `ramping-vus` executor는 하나의 실행에서 VU를 단계적으로 올리며 각 구간의 메트릭을 연속으로 수집한다. 다음 두 가지를 함께 쓰면 "VU별 성능 지표"를 얻을 수 있다.

| 도구 | 역할 |
|---|---|
| **k6 JSON 출력** (`--out json`) | 초당 http_req_duration, http_req_failed 등 time-series 데이터 |
| **Grafana** | Spring 애플리케이션의 HikariCP, JVM thread, 메모리 등 실시간 시스템 메트릭 |

k6 JSON의 타임스탬프와 Grafana의 시간축을 맞추면, **"t분에 VU가 몇 명이었고 그 시간에 HikariCP 사용률이 얼마였는가"**를 하나의 타임라인에서 분석할 수 있다.

---

### 단일 테스트 Stage 설계 (공통)

```
워밍업:          30s → 1000 VU
1000 VU 유지:   3min
2000 VU 진입:   1min ramp
2000 VU 유지:   3min
4000 VU 진입:   1min ramp
4000 VU 유지:   3min
7000 VU 진입:   1min ramp
7000 VU 유지:   3min
10000 VU 진입:  1min ramp
10000 VU 유지:  3min
쿨다운:          1min → 0 VU

총 소요 시간: 약 22분
```

k6 YAML 형태:
```javascript
stages: [
  { duration: '30s',  target: 1000  },
  { duration: '3m',   target: 1000  },
  { duration: '1m',   target: 2000  },
  { duration: '3m',   target: 2000  },
  { duration: '1m',   target: 4000  },
  { duration: '3m',   target: 4000  },
  { duration: '1m',   target: 7000  },
  { duration: '3m',   target: 7000  },
  { duration: '1m',   target: 10000 },
  { duration: '3m',   target: 10000 },
  { duration: '1m',   target: 0     },
]
```

**각 "유지(hold)" 구간에서 메트릭을 추출**하면 깨끗한 "VU수 → 지표값" 데이터 포인트를 얻는다.

---

### 지표 추출 방법 (k6 JSON 출력)

k6는 테스트 종료 시 터미널에 **summary**를 출력한다.  
커스텀 `Trend` / `Rate` 메트릭은 built-in 메트릭과 함께 이 summary에 자동으로 표시된다.

```
# k6 summary 출력 예시 (DB Read 테스트)
✓ status 200

db_read_ttfb............: avg=42ms   p(90)=180ms  p(95)=420ms  p(99)=1800ms
db_read_duration........: avg=55ms   p(90)=200ms  p(95)=450ms  p(99)=2100ms
db_read_error_rate......: 0.00%  ✓ 0      ✗ 0
db_read_5xx_rate........: 0.00%  ✓ 0      ✗ 0

http_req_duration.......: avg=55ms   p(90)=200ms  p(95)=450ms
http_req_failed.........: 0.00%  ✓ 0      ✗ 0
```

**구간별(VU별) 데이터가 필요하면** `--out json` 으로 저장 후 hold 구간 타임스탬프로 필터링한다.  
Grafana 대시보드가 있으면 그쪽에서 시계열로 보는 것이 훨씬 직관적이다.

---

### 리소스 요구사항 (고VU 주의)

| VU 수 | k6 메모리 (추정) | Spring 부하 | 비고 |
|---|---|---|---|
| 1,000 | ~200MB | 낮음 | 현재 0% 실패 달성 구간 |
| 4,000 | ~800MB | 중간 | 새로운 병목 탐색 시작 예상 |
| 10,000 | ~2GB | 높음 | EC2 메모리 여유분 확인 필요 |

EC2에서 k6 컨테이너 실행 시 Spring 컨테이너(`--memory 8g`)와 k6 컨테이너가 메모리를 나눠 쓴다.  
10000 VU 실행 전 `free -h`로 여유 메모리를 확인하고, 부족하면 VU 상한을 7000으로 제한한다.

```bash
# EC2에서 메모리 확인
free -h
# 또는
docker stats --no-stream
```

---

## 3. 지표 트래킹 목록

### k6 커스텀 메트릭 — 각 테스트 파일에 이미 포함됨

테스트 종료 후 터미널 summary에서 아래 메트릭을 확인한다.

| 메트릭 | 파일 | 의미 | 병목 신호 |
|---|---|---|---|
| `db_read_ttfb` | test_db_read.js | 서버 처리 시간 (DB 쿼리 + HikariCP 대기) | p95 급등 → 커넥션 풀 고갈 또는 slow query |
| `db_read_duration` | test_db_read.js | 전체 응답 시간 | — |
| `db_read_5xx_rate` | test_db_read.js | 서버 에러율 | 0 초과 → HikariCP 타임아웃 |
| `db_read_error_rate` | test_db_read.js | 전체 실패율 | — |
| `db_write_ttfb` | test_db_write.js | 서버 처리 시간 (트랜잭션 커밋 포함) | p95 급등 → 락 경합 또는 커넥션 대기 |
| `db_write_4xx_rate` | test_db_write.js | 클라이언트 에러율 | 높으면 → 주소 검증 실패 (fixture 문제) |
| `db_write_5xx_rate` | test_db_write.js | 서버 에러율 | 높으면 → HikariCP 고갈 |
| `io_ttfb` | test_external_io.js | 서버 처리 시간 (RPC 대기 포함) | p95 수백ms → 캐시 미스 + RPC 직렬 대기 |
| `io_connect_time` | test_external_io.js | TCP 연결 시간 | 높으면 → RPC HTTP 커넥션 풀 고갈 |
| `io_5xx_rate` | test_external_io.js | 서버 에러율 | 높으면 → 스레드 포화 또는 RPC 타임아웃 |

**`res.timings` 값의 의미 (공통)**

```
res.timings.connecting  → TCP 핸드셰이크 시간. 커넥션 풀 고갈 시 급증.
res.timings.waiting     → TTFB. 서버가 요청을 받고 첫 바이트를 보낼 때까지. 쿼리/RPC 대기가 여기 반영.
res.timings.receiving   → 응답 바이트 수신 시간. 응답 크기가 크면 증가.
res.timings.duration    → 전체 = connecting + sending + waiting + receiving
```

### Grafana 패널 목록 (테스트 중 실시간 모니터링)

| 패널 | 메트릭 | 병목 신호 |
|---|---|---|
| HikariCP 활성 커넥션 | `hikaricp_connections_active` | max에 붙어 있으면 풀 고갈 |
| HikariCP 대기 | `hikaricp_connections_pending` | 0 이상이면 커넥션 경합 |
| JVM 스레드 상태 | `jvm_threads_states` (blocked/waiting) | blocking 급증이면 스레드 포화 |
| JVM 메모리 사용 | `jvm_memory_used_bytes` | GC 부하 모니터링 |
| CPU 사용률 | `system_cpu_usage` | 100% 근접 시 연산 병목 |
| HTTP 요청 처리율 | `http_server_requests_seconds_count` | 처리량 감소 확인 |

---

## 4. API별 병목 진단 방법

> 진단은 반드시 **증상 확인 → 시스템 메트릭 → DB/코드 레벨** 순서로 진행한다.  
> 해결책은 원인이 확인된 이후에 결정한다.

---

### ① DB Read 병목 진단

**예상 병목**: HikariCP 커넥션 풀 고갈 / 느린 쿼리 (인덱스 미스, N+1)

#### Step 1 — k6 에러 패턴 확인
```
p95 급증 + 실패율 급등 → DB 커넥션 타임아웃 (500 에러) 가능성
p95 완만한 증가 + 낮은 실패율 → 쿼리 자체가 느려지는 것
```

#### Step 2 — HikariCP 확인 (Grafana)
```
hikaricp_connections_active / hikaricp_connections_max 비율이 1에 가까우면 → 풀 고갈
hikaricp_connections_pending > 0 이 지속되면 → 대기 큐 발생 중
```

#### Step 3 — 실행 중인 쿼리 확인 (EC2 터미널) ← **테스트 중 실행**

k6가 부하를 주는 동안 별도 터미널에서 실행한다.  
현재 DB에서 무슨 쿼리가 얼마나 오래 걸리는지 실시간으로 보여준다.

```bash
# 부하 테스트 진행 중에 별도 터미널에서 반복 실행 (watch 사용 가능)
watch -n 2 'docker exec jc-postgresql-dev psql -U jcdev_admin -d jackpotchain_dev -c "
SELECT pid, state, wait_event_type, wait_event,
       now() - query_start AS duration, left(query, 80)
FROM pg_stat_activity
WHERE state != '"'"'idle'"'"'
ORDER BY duration DESC
LIMIT 20;"'
```

**읽는 법**
- `state = active` 쿼리가 수십 개 이상 + duration이 초 단위 → 쿼리가 느린 것
- `wait_event_type = Lock` → 락 경합 (write 테스트에서 주로 발생)
- `wait_event_type = Client` → 쿼리는 끝났는데 커넥션을 돌려주지 않는 상태

#### Step 4 — 실행 계획 확인 ← **테스트 전 또는 테스트 후 원인 파악용**

Step 3에서 특정 쿼리가 느리다는 것을 확인한 **다음**, 그 쿼리의 실행 계획을 분석한다.  
부하가 없는 상태(테스트 전 또는 후)에서 실행해야 정확한 플랜을 얻는다.

```bash
docker exec jc-postgresql-dev psql -U jcdev_admin -d jackpotchain_dev -c "
EXPLAIN (ANALYZE, BUFFERS)
SELECT * FROM wallet_activity
WHERE wallet_address = 'X5syHSB...'
ORDER BY created_at DESC
LIMIT 20;"
```
- `Seq Scan` 등장 → `(wallet_address, created_at DESC)` 인덱스 추가 필요
- `Index Scan`이어도 `Buffers: shared read` 가 높으면 → 캐시 미스, 디스크 I/O

#### 원인별 해결 방향

| 진단 결과 | 원인 | 해결 방향 |
|---|---|---|
| HikariCP active = max | 커넥션 풀 부족 | `DB_POOL_MAX_SIZE` 증가 또는 쿼리 단축 |
| Seq Scan | 인덱스 없음 | `(wallet_address, created_at DESC)` 복합 인덱스 추가 |
| N+1 쿼리 패턴 | fetch join 미적용 | `@EntityGraph` 또는 `@Query` with JOIN FETCH |

---

### ② DB Write 병목 진단

**예상 병목**: HikariCP 고갈 / 커밋 지연 / DB 테이블 팽창으로 인한 인덱스 재구성

#### Step 1 — 에러 유형 분류
```
400 Bad Request 급증 → isValidAddress() 검증 실패 (fixture 주소 형식 문제)
500 급증          → DB 커넥션 고갈 또는 INSERT 경합
latency 점진 증가  → 테이블 팽창으로 인한 인덱스 재구성 오버헤드
```

#### Step 2 — DB INSERT 현황 확인
```bash
docker exec jc-postgresql-dev psql -U jcdev_admin -d jackpotchain_dev -c "
SELECT n_tup_ins, n_tup_upd, n_live_tup, n_dead_tup
FROM pg_stat_user_tables
WHERE relname = 'wallet';"
```
- `n_dead_tup` 급증 → VACUUM 필요

#### Step 3 — 락 대기 확인
```bash
docker exec jc-postgresql-dev psql -U jcdev_admin -d jackpotchain_dev -c "
SELECT blocked.pid, blocked.query, blocking.pid AS blocking_pid
FROM pg_stat_activity blocked
JOIN pg_stat_activity blocking
  ON blocking.pid = ANY(pg_blocking_pids(blocked.pid));"
```

#### Step 4 — 체크포인트 빈도 확인
```bash
docker exec jc-postgresql-dev psql -U jcdev_admin -d jackpotchain_dev -c "
SELECT checkpoints_timed, checkpoints_req, checkpoint_write_time
FROM pg_stat_bgwriter;"
```
- `checkpoints_req` 가 `checkpoints_timed`보다 높으면 → write 부하로 강제 체크포인트 발생 중

#### 원인별 해결 방향

| 진단 결과 | 원인 | 해결 방향 |
|---|---|---|
| 400 급증 | 주소 검증 실패 | write-wallets.json fixture 사용 또는 randomString 방식 수정 |
| HikariCP 고갈 | 동시 트랜잭션 수 초과 | 풀 사이즈 증가 |
| checkpoints_req 높음 | write throughput 과부하 | `max_wal_size` 증가 또는 write 테스트 VU 축소 |

---

### ③ I/O (RPC) 병목 진단

**예상 병목**: JVM 스레드 상태 / HTTP 커넥션 풀 (RPC 클라이언트) / Redis TTL 미스

#### Step 1 — k6 타이밍 분해로 병목 위치 파악
```javascript
// k6 스크립트에서 출력 추가
console.log(`VU${__VU} connect:${res.timings.connecting}ms ttfb:${res.timings.waiting}ms total:${res.timings.duration}ms`);
```
- `connecting` 높음 → HTTP 커넥션 풀 고갈 (RPC 클라이언트 TCP 연결 신규 생성 중)
- `waiting` 높음 → 서버 내부 처리 지연 (RPC 응답 대기 또는 스레드 경합)
- `receiving` 높음 → 네트워크 또는 응답 크기 문제

#### Step 2 — JVM 스레드 상태 확인
```bash
# Actuator로 확인
curl http://localhost:8091/actuator/metrics/jvm.threads.states | python3 -m json.tool

# 또는 EC2 터미널에서 실시간 확인
watch -n 1 'docker exec jc-spring-dev sh -c "jstack 1 2>/dev/null | grep -E \"BLOCKED|WAITING\" | wc -l"'
```
- BLOCKED/WAITING 스레드 수가 수백 개 → 가상 스레드가 적용되지 않은 구간 또는 컨텍스트 스위칭 임계점 도달

#### Step 3 — RPC 노드 직접 레이턴시 확인
```bash
# RPC 호출 자체가 느린지 확인
docker exec jc-spring-dev sh -c \
  "time curl -s -X POST http://jc-node-dev:8776 \
    -H 'Content-Type: application/json' \
    -d '{\"method\":\"getblockcount\",\"params\":[]}'"
```
- 응답이 100ms 이상이면 → 노드 자체 부하 (블록체인 노드 리소스 문제)

#### Step 4 — Redis 캐시 히트율 확인
```bash
docker exec jc-redis-dev redis-cli \
  -a "kKwpjZ02uoK7c/uqGei798iD64GzrKgh" \
  INFO stats | grep -E "keyspace_hits|keyspace_misses"

# 히트율 = hits / (hits + misses)
# 히트율이 낮으면 → TTL이 너무 짧거나 캐시 키 분산 문제
```

#### Step 5 — HTTP 커넥션 풀 (Apache HttpClient) 확인
```bash
# Spring Actuator에서 httpclient 메트릭 확인 (노출 설정 필요)
curl http://localhost:8091/actuator/metrics | grep -i http
curl http://localhost:8091/actuator/metrics/httpcomponents.httpclient.pool.available
```

#### 원인별 해결 방향

| 진단 결과 | 원인 | 해결 방향 |
|---|---|---|
| `connecting` 높음 | RPC HTTP 커넥션 풀 부족 | `maxTotal` / `maxPerRoute` 증가 |
| BLOCKED 스레드 급증 | 가상 스레드 임계점 도달 또는 syncToTip lock 경합 | CompletableFuture executor 명시적 지정 |
| RPC 자체 > 100ms | 노드 과부하 | limit=1 유지, 노드 리소스 확인 |
| Redis 히트율 < 90% | TTL이 너무 짧음 | dashboard TTL 3s → 10s로 증가 검토 |

---

## 5. 포트폴리오 그래프 설계

### 그래프 4종 구성

#### Graph A — "부하 증가에 따른 p95 레이턴시 추이" (3종 API 한 장)
```
Y축: p95 응답시간 (ms, 로그스케일)
X축: VU 수 (1000 / 2000 / 4000 / 7000 / 10000)
선:  ● DB Read   ▲ DB Write   ■ I/O RPC
```
- 각 API 유형이 서로 다른 VU 임계점에서 급등하는 모습을 한 차트에서 보여줌
- "병목은 API 유형마다 다르다"는 핵심 메시지를 전달

#### Graph B — "실패율 곡선 — Before vs After" (API별 서브플롯 × 3)
```
Y축: 실패율 (%)    X축: VU 수
Before 선 (점선, 붉은 계열): Phase 1 순정 상태
After  선 (실선, 녹색 계열): Phase 4 최적화 상태
```
> **실패율 선택 이유**: 성공률 99%→99.5% 변화는 시각적으로 밋밋하지만  
> 실패율 42%→0.5% 변화는 극적이다. 포트폴리오에서 "개선 전후"를 보여줄 때 실패율이 낫다.

#### Graph C — "개선 단계별 폭포수 차트" (I/O API, 1000 VU 기준)
```
X축: Phase 1 → Phase 2 → Phase 3 → Phase 4
Y축: p95 응답시간 (ms)
막대 위: 각 Phase에서의 감소폭 (ms 및 %)
```
- "어떤 변경이 얼마나 효과적이었는가"를 단계별로 드러냄
- 면접에서 "가장 임팩트 있었던 변경은?" 질문에 수치로 답할 수 있음

#### Graph D — "HikariCP 커넥션 점유율 vs VU" (DB 병목 원인 증거)
```
Y축: HikariCP active / max (%)
X축: 시간 (VU 구간 레이블 표기)
선:  Before (풀 포화 → 실패 급증)  /  After (안정적 유지)
```
- "DB 커넥션 풀 고갈이 실패율 급등의 원인"이라는 인과관계를 수치로 뒷받침
- 기술 깊이를 보여주는 그래프

---

## 6. 테스트 실행 절차

### 사전 준비

```bash
# 1. pull 및 컨테이너 재빌드 (N+1 수정 반영)
cd ~/deploy-repo && git pull
docker stop jc-spring-dev && docker rm jc-spring-dev
docker build -t jooyoonjang/jackpotchain-be:perf-test ./BE-ssatto
# (이전 docker run 명령어 동일하게 실행)

# 2. 기동 확인
docker logs -f jc-spring-dev | grep -E "Started|ERROR"

# 3. 토큰 갱신 (DB Read 테스트용)
source venv/bin/activate
python3 perf/setup/refresh_tokens.py --base-url http://localhost:8091

# 4. write fixture 확인 (DB Write 테스트용)
ls perf/fixtures/
# write-wallets.json 없으면 → test_db_write.js의 randomString 방식으로 진행하되
# 응답이 400 이면 주소 형식 문제 → prepare_wallets.py 참고하여 fixture 생성
```

### 테스트 실행 (3종 순차 실행)

> **K6_VUS 환경변수는 불필요하다.**  
> 각 k6 스크립트의 `stages` 에 VU 증가 스케줄(1000→10000)이 하드코딩되어 있으므로  
> 명령어 한 번이면 자동으로 1000 → 2000 → 4000 → 7000 → 10000 VU 를 순차적으로 테스트한다.

```bash
# ① DB Read  (22분, 1000 → 10000 VU 자동 증가)
docker run --rm -i \
  -v "$(pwd)/perf:/perf" \
  --network dev-net \
  -e BASE_URL=http://jc-spring-dev:8080 \
  grafana/k6 run \
    --out json=/perf/results/stress_db_read_$(date +%Y%m%d_%H%M%S).json \
    /perf/k6/test_db_read.js

# ② DB Write  (16분, 1000 → 5000 VU 자동 증가 / 테이블 팽창 방지로 상한 5000)
docker run --rm -i \
  -v "$(pwd)/perf:/perf" \
  --network dev-net \
  -e BASE_URL=http://jc-spring-dev:8080 \
  grafana/k6 run \
    --out json=/perf/results/stress_db_write_$(date +%Y%m%d_%H%M%S).json \
    /perf/k6/test_db_write.js

# ③ I/O RPC  (22분, 1000 → 10000 VU 자동 증가)
docker run --rm -i \
  -v "$(pwd)/perf:/perf" \
  --network dev-net \
  -e BASE_URL=http://jc-spring-dev:8080 \
  grafana/k6 run \
    --out json=/perf/results/stress_io_$(date +%Y%m%d_%H%M%S).json \
    /perf/k6/test_external_io.js
```

> 각 테스트 사이 Grafana에서 HikariCP, JVM 메트릭이 baseline 수준으로 회복된 것을 확인한 후 다음 테스트를 시작한다.

---

## 7. 포트폴리오 서술 구조

```
[현재 상태]
"Phase 4(Virtual Thread + Cache)에서 1000 VU 실패율 0%를 달성했다.
 이제 그 한계를 10000 VU까지 밀어붙이며, DB Read / Write / I/O 세 유형이
 각각 어떤 VU에서 어떤 이유로 다시 무너지는지 탐색한다."

[고민]
"같은 1000 VU라도 DB Read는 커넥션 풀이 병목이고,
 I/O는 스레드 상태가 병목이고, DB Write는 INSERT 처리량이 병목일 수 있다.
 이 세 가지를 하나의 테스트로 묶으면 원인 진단이 흐려진다."

[방법]
"API 유형별로 분리 테스트 → Grafana로 시스템 메트릭 실시간 추적
 → pg_stat_activity / jstack으로 DB·JVM 레벨 원인 확인
 → 원인에 맞는 해결책 적용 → 재측정"

[성과]
Graph A: VU별 p95 추이로 각 API의 임계점 비교
Graph B: Before/After 실패율 곡선으로 개선 효과 수치화
Graph C: Phase별 폭포수로 "어떤 변경이 얼마나 기여했는가" 설명
Graph D: HikariCP 점유율로 DB 병목 원인 가시화

[배운 점]
"가상 스레드는 I/O 대기를 없애지만 DB 커넥션 풀은 별도로 설계해야 한다.
 병목은 한 번에 드러나지 않고 제거할 때마다 다음 병목이 나타난다(계단식 병목)."
```
