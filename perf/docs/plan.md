# JackpotChain Backend 성능 튜닝 및 최적화 계획

본 문서는 `GET /blockchain/dashboard`, `GET /lotto/overview`, `GET /lotto/entries` 3대 핵심 API의 성능 병목(직렬 RPC 호출 및 DB 커넥션 풀 고갈)을 근본적으로 해결하기 위한 작업 및 테스트 계획서입니다.

---

## 1. 튜닝 목표 및 핵심 개선 사항

### 🔴 문제점 요약
1. **DB 커넥션 아사 (HikariCP Starvation)**: DB 쿼리가 단 1줄도 없는 API(`Lotto Overview`, `Dashboard` 등)에 무의미한 `@Transactional`이 설정되어, 네트워크 I/O(외부 파이썬 노드 통신)가 끝날 때까지 DB 커넥션을 인질로 잡고 있음.
2. **직렬 RPC I/O 지연**: 하나의 API 내에서 3회~23회의 RPC 호출을 순서대로(Sequential) 기다리고 있어 레이턴시가 겉잡을 수 없이 길어짐.

### 🟢 해결 방안
1. **불필요한 `@Transactional(readOnly=true)` 전면 제거**: 불필요한 DB 커넥션 점령 원천 차단.
2. **가상 스레드(Virtual Thread) + `CompletableFuture` 도입**: 직렬 대기 시간을 1번의 병렬 대기로 압축하고 톰캣 스레드 큐잉 현상을 해소.

---

## 2. API별 상세 반영 계획

### ① `GET /blockchain/dashboard` (대시보드)
* **현재 상태**: 단 1회의 요청에 RPC 23회를 직렬로 호출.
* **개선 계획**:
  * `BlockchainQueryService.getDashboard()` 내부 RPC 호출을 `CompletableFuture`와 가상 스레드 풀을 활용하여 병렬화.
  * 블록 10개 조회 1개 그룹, Info/Peer/Mempool 1개 그룹으로 묶어서 동시 비동기 호출.

### ② `GET /lotto/overview` (로또 개요)
* **현재 상태**: `@Transactional(readOnly=true)` 존재, RPC 3회(`balances`, `pool`, `info`) 직렬 호출.
* **개선 계획**:
  * `LottoService.getOverview()`에 선언된 `@Transactional` 전면 제거.
  * 3개의 RPC 호출을 `CompletableFuture`를 통해 비동기로 1방에 날린 뒤 합침.

### ③ `GET /lotto/entries` (나의 로또 참여 내역)
* **현재 상태**: DB 조회 자체는 필요하나, "DRAWING(추첨 중)" 상태의 티켓이 여러 장일 경우, 채굴된 최신 블록들의 해시를 가져오기 위해 반복문 안에서 RPC가 수십 번 직렬로 폭격됨.
* **개선 계획**:
  * DB 트랜잭션 범위는 최소한으로 유지.
  * 조회해 온 엔티티들의 부분 결과(`computePartialResultNumbers`) 계산 시 발생하는 다중 RPC 호출을 `CompletableFuture`로 병렬 최적화.

---

## 3. 테스트 진행 순서 (TDD & 점진적 측정)

**목적**: "Redis 캐시가 모든 병목을 덮어버리는 현상"을 막고, **가상 스레드+비동기 구조 자체가 성능을 얼마나 끌어올리는지 순수하게 측정**하기 위함.

### [Phase A] 환경 초기화 (Baseline 세팅)
1. **Redis 캐시 롤백 (임시 제거)**
   * `CacheConfig` 또는 서비스 로직에서 대시보드 및 로또 개요 관련 `@Cacheable` 어노테이션을 잠시 주석 처리하거나 제거한다.
2. 부하 테스트(k6, 500VU/1000VU)를 돌려 캐시가 없을 때의 처참한 '초기 쌩 성능(Baseline)'을 기록한다.

### [Phase B] 핵심 아키텍처 개선 (Virtual Thread + CompletableFuture)
1. `application.yml`에 `spring.threads.virtual.enabled: true` 활성화.
2. 세 가지 API의 불필요한 `@Transactional` 제거 및 `CompletableFuture` 비동기 로직 반영.
3. 부하 테스트 2차 진행.
   * **기대 효과**: 캐시가 없는 상태임에도 불구하고 직렬 23번 대기가 1번 대기로 줄어들고, 1000VU가 큐잉 없이 통과되므로 **p95 지연 시간이 혁명적으로 감소(예: 9초 → 0.3초 이내)**함을 증명.

### [Phase C] 캐시 재도입 (Final Touch)
1. **Redis 캐시 원복 (`@Cacheable` 다시 켜기)**
2. 최종 부하 테스트 진행.
   * **기대 효과**: 캐시 히트 시에는 당연히 0ms 수준으로 즉각 응답. 
   * **궁극적 달성**: 3초 뒤 캐시가 만료되어 1000명이 동시에 쌩 API를 찌르는 '캐시 스탬피드(Stampede)' 상황이 터지더라도, Phase B에서 구조를 완벽히 짰기 때문에 서버가 터지지 않고 부드럽게 넘김을 확인.
