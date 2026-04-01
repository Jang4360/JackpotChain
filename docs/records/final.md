## 1) 프로젝트 개요 (30초 소개 스크립트 포함)

- **프로젝트명**: JackpotChain
- **기간**: 2026.03 (자율 프로젝트, 약 4주)
- **팀 구성**: BE 2 / FE 2 / Blockchain 1 (풀스택 겸업)
- **내 역할**: **백엔드 + 인프라** (블록체인 연동 파이프라인, 인증/보안, CI/CD 배포, 성능 최적화, 모니터링)
- **한 줄 소개**: **Python으로 직접 구현한 UTXO 블록체인 위에서 운영하는 온체인 로또 서비스 — 블록체인 원리부터 운영 장애 대응, 성능 최적화까지 실제로 경험했습니다.**
- **기술 스택**: Spring Boot 3.x / React 19 / Python(asyncio) / PostgreSQL 16 / Redis / RabbitMQ / AWS EC2 / Jenkins / Docker / Nginx(Blue/Green) / Prometheus / Grafana / Loki
- **GitHub**: (추가)

### 구두 정리

> JackpotChain은 Bitcoin의 UTXO 모델을 참고해 Python으로 직접 구현한 블록체인 위에서
> 온체인 로또(Commit-Reveal)를 운영하는 풀스택 서비스입니다.
>
> 저는 백엔드/인프라 담당으로 **Python 블록체인 노드 ↔ Spring Boot 간 이벤트 파이프라인 설계**, **Non-Custodial 지갑 인증(Challenge-Signature + JWT)**, **Blue/Green 무중단 배포 파이프라인**, **k6 기반 성능 테스트 및 Redis 캐싱 최적화**를 담당했습니다.
>
> 특히 API 핸들러에서 블록체인 동기화를 인라인 호출하던 구조가 쿼리 폭증을 유발한 문제를 백그라운드 스케줄러 분리로 해결했고,
> Blue/Green 배포 전환 공백(~30초) 동안 블록 이벤트가 유실되는 문제를 **RabbitMQ + Transactional Outbox 패턴**으로 해결해 블록 동기화 평균 지연을 3.81초 → 1.52초로 60% 단축하고 이벤트 유실률 0%를 달성했습니다.

---

## 2) 기획 배경 및 문제 정의

### 문제 인식

- 블록체인의 핵심 원리(UTXO, PoW, Commit-Reveal 무작위성)를 **"실제 운영 가능한 서비스"로 체험**하고 싶었다.
- 이론으로만 알던 블록체인을 직접 구현하고, 그 위에서 실제 비즈니스(로또)를 돌려봄으로써 **운영·정합성·장애 대응까지 체득**하는 것이 목표였다.

### 해결 방향

- Python으로 Bitcoin 참고 UTXO 블록체인(PoW 채굴, P2P 네트워킹, JSON-RPC 서버, Commit-Reveal 로또)을 직접 구현한다.
- Spring Boot 백엔드가 RPC 조회 또는 RabbitMQ 이벤트 큐를 통해 블록체인 노드와 연동하며 비즈니스 로직을 처리한다.
- React 프론트엔드와 TUI 채굴 클라이언트로 사용자가 직접 참여할 수 있는 구조를 만든다.

### 내가 기획에 기여한 부분

- Spring Boot가 블록체인 노드를 **RPC로 직접 Query하거나**, 노드가 **RabbitMQ를 통해 이벤트를 Push**하는 이중 구조를 제안해 실시간성과 신뢰성을 동시에 확보했다.
- 지갑 인증을 Non-Custodial 방식(서버에 Private Key 전송 없음)으로 설계하는 구조를 제안해 **블록체인 서비스의 핵심 신뢰 원칙**을 지켰다.

---

## 3) MVP 핵심 기능 (내 기여 중심)

### ① Python UTXO 블록체인 직접 구현 + RPC 연동

- **한 줄 설명**: Bitcoin 참고 PoW 블록체인(UTXO, P2P, JSON-RPC)을 직접 구현하고 Spring Boot가 JSON-RPC Client로 상태를 조회한다.
- **내 구현**: `JackpotChainHttpRpcClient` — `getblockcount`, `getbalances`, `listunspent`, `sendrawtransaction` 등 RPC 메서드 래핑 + 읽기/쓰기 분리 재시도 전략 + Circuit Breaker(Resilience4j) + Redis Fallback 캐싱.

### ② 블록 이벤트 실시간 전달 (RabbitMQ + Transactional Outbox)

- **한 줄 설명**: 블록체인 노드가 새 블록을 채굴하면 RabbitMQ Topic Exchange를 통해 Spring Boot에 즉시 이벤트를 전달하고, Outbox 패턴으로 유실을 원천 차단한다.
- **내 구현**: Node → `jackpotchain.events` Topic Exchange → `block.sync.queue` → `BlockSyncListener` + Outbox 테이블 원자적 저장 + DLQ + 지수 백오프 재시도.

### ③ 온체인 로또 (Commit-Reveal 무작위성 보장)

- **한 줄 설명**: 블록 해시를 무작위성의 원천으로 사용하는 Commit-Reveal 로또로 조작 불가한 공정성을 보장한다.
- **내 구현**: Commit 트랜잭션 검증 → 결과 확정 시점(N+18 블록) 관리 → Claim 처리 API + 상태 전이 무결성(`DRAWING → WINNING/LOSING → CLAIMED`) 보장 + 멱등키(Redis TTL 24h)로 중복 TX 제출 차단.

### ④ Non-Custodial 지갑 인증 (Challenge-Signature + JWT)

- **한 줄 설명**: 브라우저에서 Private Key를 서버에 보내지 않고 서명만으로 소유권을 증명하는 블록체인형 인증을 구현한다.
- **내 구현**: Challenge 발급(Redis TTL 5분) → 클라이언트 secp256k1 서명 → 서버 검증(Public Key로 Address 재도출 비교) + JWT Access Token(15분) + Refresh Session(HttpOnly Cookie, Rotation) + JWT subject ↔ walletAddress 일치 검증.

### ⑤ Blue/Green 무중단 배포 + 모니터링

- **한 줄 설명**: GitLab push → Jenkins → Docker Hub → EC2 자동 배포, 실패 시 즉시 Rollback이 가능한 파이프라인과 관측성 스택을 구성한다.
- **내 구현**: Jenkinsfile + `deploy-prod.sh` + `switch-color.sh` + `rollback.sh` + Prometheus/Grafana/Loki/Promtail/cAdvisor 모니터링 스택 + Grafana Alert(CB OPEN 즉시, RPC p95 > 3s).

---

## 4) 핵심 설계 포인트 3가지

## (1) 블록체인 이벤트 파이프라인: RPC 조회 + RabbitMQ 이벤트 이중 구조

### 전체 구조

```
[조회 경로]
Spring Boot → JSON-RPC → JackpotChain Node
  (잔액, UTXO, 로또 참여 여부 등 실시간 상태는 RPC 직접 조회)

[이벤트 경로]
JackpotChain Node → RabbitMQ Topic Exchange
  → block.sync.queue → BlockSyncListener (DB 읽기 모델 갱신)
  → Outbox 테이블 원자적 저장 → OutboxDispatcher 발행
  → DLQ로 실패 메시지 격리
```

### 읽기/쓰기 RPC 분리 전략

- **읽기 RPC** (`getblockcount`, `getjackpotpool` 등): Circuit Breaker 감싸기 + 최대 2회 재시도(500ms 간격) + Redis Fallback 캐싱(CB OPEN 시 마지막 성공값 반환).
- **쓰기 RPC** (`sendRawTransaction`): Circuit Breaker만, 재시도 없음. 블록체인 TX는 멱등하지 않아 재시도하면 이중 지불 위험이 있으므로 멱등키(idempotencyKey)로 클라이언트 재시도를 서버에서 흡수.

### 모니터링 알림 설계

- CB OPEN 진입 즉시/2분 지속/Fallback 사용 중 → Grafana Discord 알림.
- 기존 `rpc_error rate > 0.1` 알림은 CB 도입 후 CB OPEN 시 RPC 호출 자체가 차단되어 에러율이 0으로 떨어지는 역설이 생겨 `resilience4j_circuitbreaker_state == 1` 직접 감지로 교체.

---

## (2) Non-Custodial 지갑 인증: 레이어형 Browser-Wallet Auth

### 인증 플로우

```
브라우저: IndexedDB 암호화 Keystore (Private Key 서버 전송 금지)
  → POST /auth/challenge  (서버: nonce 생성, Redis TTL 5분 저장)
  → 브라우저 로컬 secp256k1 서명 (Private Key 외부 노출 없음)
  → POST /auth/verify  (서버: 서명 검증 + Public Key로 Address 재도출 비교)
  → JWT Access Token (15분, stateless)
  + Refresh Session (HttpOnly Cookie, SHA-256 해시 DB 저장, Rotation)

보호 API: JWT subject == 요청 walletAddress 일치 검증 (타 지갑 접근 차단)
```

### 5개 설계 경계

| 경계 | 내용 |
|------|------|
| Custody | Private Key는 브라우저 IndexedDB 암호화 저장, 서버 전송 금지 |
| Proof | Challenge-Response로 "키를 실제로 가진다"를 암호학적 증명 |
| Session | Access Token(단기) + Refresh Session 분리 → UX + 보안 동시 확보 |
| Authorization | JWT subject ↔ 요청 wallet 일치 검증, 타인 지갑 접근 차단 |
| Browser Delivery | 환경별 SameSite/Secure 명시, Credentialed CORS Allowlist 명시 |

---

## (3) 성능 최적화: k6 부하 테스트 → 4단계 개선

### 문제 정의

- dashboard API 1건 = 블록체인 노드 RPC 23회 직렬 호출, 커넥션 풀 없음 → **p95 9,847ms**
- dashboard 100 VU가 DB 커넥션 10개를 장시간 점유 → lotto API 에러율 **84~95%**

### 단계별 개선 결과

| Phase | 주요 변경 | dashboard p95 | lotto_overview p95 | 에러율 |
|-------|---------|--------------|-------------------|--------|
| Before | 순정 코드 | 9,847ms | 4,232ms | 84~95% |
| Phase 2 | RPC TCP 커넥션 풀 (Apache HttpClient) | 9,206ms | 4,169ms | 82~94% |
| Phase 3+4 | 블록 캐시(@Cacheable TTL 10분) + Dashboard 캐시(TTL 3초) | **35ms** | 3,029ms | 73~79% |
| Phase 5 | HikariPool 증설 10→50 | **106ms** | **134ms** | **0%** |

**최종 개선율: dashboard p95 9,847ms → 106ms (-98.9%), lotto_entries p95 6,790ms → 280ms (-95.9%)**

### 4단계를 거친 이유

- Phase 2(TCP 풀): 오버헤드 감소는 됐으나 근본 원인인 "직렬 23회 RPC" 자체가 유지 → 효과 미미(-6.5%).
- Phase 3+4(캐시): Dashboard를 해결했으나 lotto VU 자체가 HikariPool을 초과 요청하는 새 병목 발견 → 원인이 바뀐 것을 파악해 Phase 5로 연결.
- **교훈**: "한 병목을 제거하면 다음 병목이 드러난다"는 성능 최적화 원칙을 직접 경험.

---

## 5) 트러블슈팅

### CASE 1. 블록체인 동기화 API 인라인 호출로 인한 쿼리 폭증

### **S (Situation)**

로컬 스택에서 FE가 10초마다 `/wallet/{address}/activities`를 폴링하자, **백엔드 컨테이너 로그에 Hibernate 쿼리가 수천 건씩 폭발적으로 출력**되며 응답 시간이 폭발했다.

이 기능은 사용자 활동 내역 조회의 핵심이라 **서비스 사용성이 즉시 붕괴**되는 이슈였다.

### **T (Task)**

- `WalletService.getActivities()` 내부에서 `BlockchainReadModelSyncService.syncToTip()`이 인라인으로 호출되어 **요청마다 쌓인 블록 전체를 동기화**하는 구조였다.
- 블록 1개당 쿼리 4회 이상 → 블록 1,000개 쌓이면 요청 1회에 4,000건 이상 발생.
- **API 응답 시간을 예측 불가로 만드는 설계적 결함**을 수정해야 했다.

### **A (Action)**

1. **원인 분석**
   - `WalletService.getActivities()`가 `syncToTip()`을 직접 호출 → 사용자 요청 스레드에서 대량 동기화 수행.
   - FE 폴링(10초 간격) × 쌓인 블록 수 = O(블록 수) 쿼리를 매 요청마다 발행.
2. **시도 A — 동기화 주기 단축 (기각)**
   - 스케줄러 주기를 5초 → 1초로 줄여 쌓이는 블록을 줄이는 방식. 근본적으로 API 핸들러와 동기화 로직의 결합을 해소하지 못함 → 폐기.
3. **최종 선택 — 백그라운드 스케줄러 분리**
   - `BlockchainSyncScheduler.java` 신규 생성: `@Scheduled(fixedDelay = 5000)`으로 5초마다 독립 실행.
   - `WalletService.getActivities()`에서 `syncToTip()` 호출 완전 제거 → API는 **DB 조회만** 수행.
   - `fixedDelay` 사용으로 이전 실행 완료 후 5초 대기, 동시 실행 방지.

### **R (Result)**

- **쿼리 수 O(블록 수) → O(1) 개선**: API 요청당 블록체인 동기화 쿼리 완전 분리.
- **응답 시간 안정화**: 수초~수십 초 지연 → 즉시 응답(DB 조회만).
- **학습**: "사용자 요청 스레드에서 실행 시간이 예측 불가한 작업은 반드시 백그라운드로 분리해야 한다" — 비즈니스 로직과 인프라 동기화 작업의 경로 분리 원칙을 내재화했다.

---

### CASE 2. 블록 노드 장애 전파 방지를 위한 시스템 격리(Isolation) 및 RabbitMQ 도입

### **S (Situation)**

초기 아키텍처에서는 백엔드 스케줄러가 블록체인 노드를 매번 동기적(Synchronous)으로 폴링하거나, 노드의 Webhook 호출을 직접 대기하는 강결합(Tight-Coupling) 상태였습니다. 
그러다 보니 **블록체인 노드가 메모리 한계나 재시작으로 잠시 뻗었을 때, 백엔드 서버의 통신 스레드들이 응답을 기다리다 병목에 걸려 연쇄적인 타임아웃(Timeout) 및 커넥션 고갈로 백엔드마저 다운되는(Cascading Failure) 치명적인 폭포수 장애**가 발생했습니다.

### **T (Task)**

- 노드의 상태(장애, 네트워크 지연)가 백엔드 서버의 생존에 타격을 주지 않도록 두 시스템 간의 **물리적·논리적 격리성(Isolation)**을 확보해야 했습니다.
- 시스템 간 결합도를 낮추고, 블록 생성 이벤트를 백엔드가 안전하게 자신의 페이스대로 소비할 수 있는 '완충 지대(Buffer)'가 필요했습니다.

### **A (Action)**

격리성 확보를 위해 여러 옵션을 저울질했습니다.

1. **시도 A — Timeout 단축 및 Try-Catch 예외 흡수 (기각)**
   - RPC 호출의 타임아웃을 극단적으로 줄이고 에러를 무시하는 방법. 
   - 일시적인 다운 방어는 되지만, 근본적인 통신 강결합은 그대로 존재하며 노드가 내려간 동안 유실된 블록 이벤트 정합성을 다시 맞추기 까다로운 구조적 한계가 있어 폐기했습니다.

2. **최종 선택 — RabbitMQ 기반 비동기 이벤트 큐 도입**
   - **왜 RabbitMQ인가?** 노드가 블록을 캐면 곧바로 RabbitMQ Queue에 던지고 빠지는(Fire and Forget) 비동기 격리 구조로 변경했습니다.
   - **완벽한 철책선(Isolation)**: 백엔드는 노드와 눈을 마주치지 않고 RabbitMQ의 큐만 쳐다봅니다. 결과적으로 **노드가 죽으면 큐가 조용할 뿐 백엔드는 쾌적하게 정상 가동**되며, 반대로 **백엔드가 죽어도 노드의 블록 이벤트는 큐 안에 안전하게 보존**됩니다.

### **R (Result)**

- **장애 격리(Isolation) 100% 달성**: Python 블록체인 노드를 강제로 종료시키는 카오스 테스트(Chaos Test) 상황에서도, 백엔드 서버는 `Connection Refused` 에러나 스레드 대기 현상 없이 유저 API들을 완벽하게 정상 서빙했습니다.
- **이벤트 유실 0건 보장**: 백엔드 배포(Blue/Green 전환) 등 서버 접속 불가 구간에도 이벤트들이 큐에 남아있어, 재기동 후 밀린 블록 갱신을 누락 없이 순서대로 소화했습니다.
- **학습**: "분산 환경에서 컴포넌트 간을 동기식으로 묶어두면 하나의 장애가 전체의 장애(Cascading Failure)로 번진다. 이를 막기 위해 메시지 브로커(MQ)를 장애 전파 차단벽(Isolation Layer)으로 활용해야 한다"는 설계의 진리를 몸소 체험했습니다.

---

## 6) 협업/프로세스

- 기능 명세서 → ERD → API 명세 → ADR(Architecture Decision Record) 순서로 **설계 문서를 먼저 확정 후 구현** — ADR로 기술 선택의 이유와 트레이드오프를 기록해 팀 정렬 유지.
- 로컬 Docker Compose 전 서비스 `condition: service_healthy` healthcheck 적용 — 의존성 순서 문제로 인한 QA 오염 방지, 블록체인 Node 기동 완료 후 Backend 시작 강제.
- BE(Spring) / FE(Vitest 40개) / Blockchain(pytest 12개) / QA 하네스 멀티 레이어 검증 + k6 E2E 부하 테스트로 성능 기준선 확보.
- Prometheus/Grafana/Loki/Promtail/cAdvisor 모니터링 스택 구성 — MDC `traceId` 기반 구조화 JSON 로그로 Loki에서 요청 단위 추적 가능.

---

## 7) 회고

### 기술적으로 아쉬운 점

- **캐시 콜드 스타트 미해결**: Redis TTL 만료 직후 첫 요청은 RPC 23회 직렬 호출이 여전히 발생. `CompletableFuture` 병렬 처리로 해결 가능하나 프로젝트 기간 내 미완.
- **1000VU 이상 처리 불가**: 500VU → 1000VU 전환 시 dashboard p95가 17ms → 4,925ms로 280배 급등. Virtual Thread(Java 21) 도입 또는 Spring 스레드 풀 튜닝이 필요하나 미반영.
- **stale 캐시 표시 미흡**: CB OPEN 시 Redis Fallback 값을 반환할 때 응답 DTO에 `stale: true`, `asOf` 타임스탬프가 없어 사용자가 구식 데이터를 현재값으로 오인할 수 있음.

### 성장한 부분 (정체성으로 연결)

- **"한 병목을 제거하면 다음 병목이 드러난다"는 성능 사고방식**: 4단계(TCP 풀 → 블록 캐시 → Dashboard 캐시 → HikariPool 증설)를 순서대로 측정하며 병목을 추적했다.
- **신뢰성 설계의 실전 경험**: RabbitMQ + Outbox 패턴으로 "이벤트를 잃지 않는" 구조를 직접 설계하고, 실측 데이터(유실 0건, 60% 지연 단축)로 검증했다.
- **ADR 문서화 내재화**: 기술 선택을 할 때 "왜 이 결정인가, 무엇을 포기했는가"를 문서로 남기는 습관 확립.
- **브라우저 전달 레이어까지 포함한 인증 설계**: Cookie/CORS 정책 실패를 겪으며 인증 시스템은 서버 로직뿐 아니라 환경별 전달 경계까지 명시적으로 설계해야 함을 체득.

---

## 강점 키워드

- **이벤트 신뢰성**: RabbitMQ + Outbox 패턴으로 배포 공백 이벤트 유실 0건 달성
- **성능 최적화**: k6 기반 4단계 측정 → dashboard p95 9,847ms → 106ms (-98.9%)
- **Non-Custodial 보안**: Private Key 서버 전송 없는 Challenge-Signature 인증 + Subject 기반 인가
- **운영 가능성**: Blue/Green 무중단 배포 + CB/Fallback 장애 격리 + Prometheus/Grafana/Loki 관측성

---

## 8) 포트폴리오 요약 (간략 버전)

### MVP

```
① 실시간 블록체인 대시보드
   블록 높이·잭팟 풀 잔액·최근 블록 목록·피어 현황을 실시간 폴링으로 표시하는 메인 화면

② 지갑 & 온체인 로또
   브라우저에서 키페어를 생성해 IndexedDB에 암호화 저장하고, JACK↔POT 토큰 교환 및
   블록 해시 기반 Commit-Reveal 로또 참여·결과 확인·상금 Claim까지 한 흐름으로 제공

③ 채굴 모니터링 & TUI 노드
   채굴 현황·블록 목록을 대시보드에서 확인하고, Windows 실행 파일(TUI)로 로컬에서
   직접 채굴 노드를 운영해 P2P 네트워크에 참가 가능

④ 블록체인 학습(체험)
   UTXO·PoW·Commit-Reveal 등 블록체인 핵심 개념을 인터랙티브하게 학습하는 교육 페이지
```

### 내 역할

```
백엔드: Spring Boot ↔ Python 블록체인 노드 연동 구조를 설계하고
JSON-RPC Client(읽기/쓰기 분리, Circuit Breaker, Redis Fallback)와
RabbitMQ 이벤트 소비(BlockSyncListener + Outbox + DLQ)로 전체 데이터 흐름을 담당했습니다.
Non-Custodial 지갑 인증(Challenge-Signature)과 JWT Access/Refresh 세션 구조를 설계하고
Subject 기반 인가, 환경별 Cookie/CORS 정책까지 포함한 레이어형 인증 시스템을 구현했습니다.

인프라: Jenkins 파이프라인(GitLab push → Docker 빌드 → EC2 Blue/Green 배포)과
Prometheus/Grafana/Loki 모니터링 스택, CB OPEN 기반 Discord 알림을 구성했습니다.
k6 부하 테스트로 dashboard p95 9,847ms → 106ms 개선을 4단계로 측정하고 문서화했습니다.
```

### 트러블슈팅 (대표 케이스)

```
제목: 블록체인 노드 장애 전파 방지를 위한 시스템 격리(Isolation) 및 RabbitMQ 도입
상황: 백엔드와 블록체인 노드가 동기적(Synchronous)으로 강결합되어 있어, 노드가 재시작되거나 뻗었을 때 백엔드의 통신 스레드가 대기 상태에 빠지며 동반 다운(Cascading Failure)되는 치명적인 장애가 발생.

원인: 두 시스템 간의 직접적인 API 폴링 및 Webhook 수신 방식이 원인. 수신자나 송신자 중 하나라도 비정상 상태면 통신 스레드가 묶이고 병목이 발생함.

선택지:
1) Timeout/예외 처리 강화 (기각)
단순 예외 처리로는 근본적인 강결합(Tight Coupling)을 끊어낼 수 없으며, 노드 다운 동안 생산되어 유실된 블록 이벤트에 대한 정합성 보장이 어려움.

2) RabbitMQ 도입을 통한 비동기 격리 (선택)
메시지 브로커를 중간에 두어 두 시스템의 라이프사이클을 완벽히 분리(Isolation). 노드는 블록 생성 시 MQ에 단순 이벤트 발행만 수행하고 빠지며, 백엔드는 노드 상태와 무관하게 MQ에서 자신의 페이스대로 메시지를 소비.

결과:
장애 격리 완벽 보장: 블록체인 노드를 강제 종료시켜도 백엔드는 전혀 영향을 받지 않고 유저 API를 타임아웃 없이 정상 서빙함.
이벤트 유실 완전 제거: 백엔드가 배포 중이거나 자체 장애가 발생한 동안에도 노드의 이벤트는 큐(Queue)에 안전하게 보존되어, 서버 재기동 후 잃어버린 블록 없이 100% 동기화 달성.

회고: "시스템 간 결합도가 높으면 장애가 전파된다. MQ의 진정한 가치는 단순한 속도 개선이 아니라, 어느 한쪽 서버가 죽어도 전체 시스템이 무너지지 않도록 안전망(Buffer)이자 격리 장벽(Isolation Layer) 역할을 수행하는 데 있다"는 내결함성(Fault Tolerance)의 본질을 깊이 체득함.
```
