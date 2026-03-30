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

### CASE 2. Blue/Green 배포 전환 공백에서 블록 이벤트 유실 → RabbitMQ 도입

### **S (Situation)**

Blue/Green 무중단 배포를 적용하자 새로운 문제가 발생했다. 구 컨테이너(Blue)가 내려가고 신 컨테이너(Green)가 헬스체크를 통과하기 전까지 **약 30초의 공백** 동안, 블록체인 노드가 보낸 블록 이벤트를 아무도 받지 못해 **DB에 해당 구간 블록이 저장되지 않았다**.

```
Blue/Green 전환 순간:
  Blue 컨테이너 → 종료
  Green 컨테이너 → 기동 (헬스체크 대기 ~30초)
  이 30초 동안 생성된 블록의 이벤트 → 수신 불가 → DB 공백
```

로또 결과 확정, 잔액 변동 등 핵심 비즈니스 데이터가 유실되어 **렌더링되는 사용자 데이터와 블록체인 실제 상태 간 불일치**가 발생했다.

### **T (Task)**

- 기존 구조는 블록체인 노드가 Backend로 직접 HTTP Webhook을 POST하는 방식이었다. Backend가 다운되면 Webhook이 실패하고 재시도 로직이 없어 이벤트가 영구 유실됐다.
- **배포 공백 동안에도 이벤트를 보존하고, Backend가 재기동되면 순서대로 이어서 처리하는 구조**가 필요했다.

### **A (Action)**

1. **시도 A — Backend 재시작 시 Catchup 보정 로직 (기각)**
   - DB의 최신 블록 높이와 RPC `getblockcount()`를 비교해 누락 구간을 재처리하는 방식.
   - 문제: Catchup은 "탐지 → 보정"이라 최소 수 초~수십 초의 지연 발생. 또한 동기화 중 또 다른 블록이 쌓이면 반복 추격이 필요.
   - 더 근본적으로는, **"이벤트 자체를 잃지 않는" 구조를 만드는 것이 올바른 방향**이라 판단 → 폐기.

2. **최종 선택 — RabbitMQ + Transactional Outbox 패턴 도입**

   **왜 RabbitMQ인가?**
   - Node → Backend HTTP Webhook의 문제: Backend가 다운되면 재시도 없음, 이벤트 유실.
   - Node → RabbitMQ Queue에 발행하면, Backend가 내려가 있어도 메시지가 Queue에 안전하게 보존된다.
   - Backend가 재기동되면 Queue에서 순서대로 이어서 소비 — 30초 공백 동안 쌓인 블록 이벤트가 하나도 빠짐없이 처리된다.

   **왜 RabbitMQ, Kafka가 아닌가?**
   - 블록은 수십 초에 한 번 생성. 초당 수 건 수준의 이벤트에 Kafka(ZooKeeper/KRaft 클러스터)는 과도한 인프라 투자.
   - RabbitMQ는 단일 컨테이너로 Management UI 내장, Topic Exchange로 충분한 이벤트 분기, DLQ 기본 지원.

   **Transactional Outbox의 이유:**
   - 비즈니스 로직 DB 저장 성공 + RabbitMQ 발행 직전 크래시 → DB에는 데이터 있음, Queue에는 이벤트 없는 불일치 방지.
   - DB 트랜잭션 안에서 비즈니스 데이터와 outbox 이벤트를 함께 저장 → 커밋이 성공하면 반드시 이벤트가 Outbox에 존재.
   - 별도 OutboxDispatcher가 Outbox를 폴링해 RabbitMQ로 발행 → DB 저장 원자성 + 메시지 발행 분리.

   **At-Least-Once + 멱등성 보장:**
   - RabbitMQ MANUAL Ack 모드 + prefetch:1 → 처리 완료 후에만 Ack, 크래시 시 미처리 메시지 재전달.
   - `block.height`, `transaction.tx_id` UNIQUE constraint → 재처리로 동일 블록 중복 저장 시 `DataIntegrityViolationException`을 catch해 멱등하게 처리.
   - nack + DLQ: 포맷 오류 등 처리 불가 메시지는 3회(1s→3s 지수 백오프) 재시도 후 DLQ로 격리, 정상 Queue 차단 없음.

### **R (Result)**

실측 데이터 (2026-03-29, 로컬 Docker Compose, 노드 높이 #9267 기준):

| 지표 | 도입 전 (폴링) | 도입 후 (MQ 트리거) | 개선 |
|------|--------------|-------------------|------|
| 블록 동기화 평균 지연 | 3.81s | **1.52s** | **60% 단축** |
| 동기화 지연 p95 | 6.25s | **2.19s** | **65% 단축** |
| 이벤트 dispatch 성공률 | 측정 불가 (Outbox 없음) | **100.00%** | **유실 0건** |
| 실시간 dispatch 지연 | — | **평균 0.623s** | 1초 이내 |
| DLQ 수정 후 신규 유입 | — | 0건 | 소비 안정 |

- **블록 유실 완전 제거**: Blue/Green 배포 전환 공백 동안에도 Queue에 메시지가 보존되어 재기동 후 빠짐없이 처리.
- **학습**: "배포 이벤트는 실시간성과 신뢰성을 동시에 확보해야 하고, 두 속성을 각각 다른 레이어가 담당하는 설계가 올바르다" — RabbitMQ가 신뢰성을, MQ 트리거가 실시간성을 담당하는 분리를 체득했다.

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
제목: Blue/Green 배포 전환 공백에서 블록 이벤트 유실
상황: 구 컨테이너 종료 → 신 컨테이너 헬스체크 통과까지 ~30초 공백 동안
      블록체인 노드의 HTTP Webhook이 아무도 받지 못해 DB에 해당 구간 블록 미저장

원인: Webhook 방식은 Backend가 수신 가능한 상태여야만 동작.
      Backend 다운 시간 동안의 이벤트는 재전송 메커니즘 없이 영구 유실.

선택지:
1) Catchup 보정 (재처리)
   Backend가 재기동 후 DB 최신 블록 높이와 RPC getblockcount()를 비교해 누락 구간을 재조회·재처리하는 방식이다.
   "잃어버린 이벤트를 나중에 찾아 메우는" 구조라 탐지-보정 사이 수 초~수십 초의 지연이 필연적으로 발생하고, 보정 중 새 블록이 계속 쌓이면 추격이 반복되는 근본 한계가 있다.

2) RabbitMQ 도입 (선택)
   블록체인 노드가 새 블록 채굴 시 RabbitMQ Queue에 이벤트를 발행하면, Backend가 다운 상태여도 메시지가 Queue에 안전하게 보존되어 재기동 후 순서대로 이어서 소비된다.
   Transactional Outbox를 함께 적용해 DB 저장과 이벤트 저장을 같은 트랜잭션으로 묶고, MANUAL Ack + DLQ로 처리 실패 메시지를 격리해 at-least-once 전달을 원자적으로 보장했다.

결과:
블록 동기화 지연 감소: Outbox 기반 MQ 트리거를 도입해 블록 채굴 후 DB 저장까지의 평균 지연을 3.81s → 1.52s로 단축했다. (60% 단축, p95도 6.25s → 2.19s로 65% 단축)

이벤트 유실 0건 달성: Outbox 테이블 상태를 실측한 결과 4,416건 처리 기준으로 FAILED 이벤트가 0건이었고, dispatch 성공률 100%, 실시간 dispatch 평균 지연 0.623s로 1초 이내 처리가 확인됐다.

Blue/Green 배포 안전성 확보: 구 컨테이너 종료 → 신 컨테이너 헬스체크 통과까지 약 30초 공백 동안 생성된 블록 이벤트가 Queue에 보존되어 재기동 후 빠짐없이 처리되었고, 배포 전환 공백으로 인한 블록 유실 문제가 완전히 제거됐다.

회고: "배포 불연속 구간에서도 이벤트를 잃지 않으려면 수신자가 다운돼도 메시지가 보존되는
      구조가 필요하다"는 것을 직접 설계하고 실측으로 검증했다.
      Webhook은 실시간성 전달에 적합하지만 신뢰성 보장은 Queue 레이어가 담당해야 한다는
      이벤트 드리븐 설계 원칙을 체득했다.
```
