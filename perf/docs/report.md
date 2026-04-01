# JackpotChain 성능 테스트 보고서 (Virtual Thread 지원)

> 측정일: 2026-03-31
> 측정 도구: k6 (로컬 Docker Compose 환경)
> 측정 대상 API: `GET /api/v1/blockchain/dashboard`, `GET /api/v1/lotto`, `GET /api/v1/lotto/entries`

---

## 1. 테스트 목적 및 대상

**목적:**
기존 시스템은 다중 RPC 호출과 블로킹 `I/O` 대기로 인해 고부하 트래픽(1000 VU) 시 JVM 스레드와 DB 커넥션 풀(HikariPool)이 동시에 고갈되는 문제를 안고 있었습니다. 
이번 성능 테스트에서는 **가상 스레드(Virtual Thread)와 CompletableFuture 병렬 처리**를 도입하여 1000 VU의 극한 부하에서도 에러 없는 안정적인 시스템을 구축하는 과정과 수치를 기록합니다.

**테스트 대상 API와 부하 구성:**
- `dashboard` (100 VU) : 최신 블록 10개 조회 (RPC 직렬 호출의 온상)
- `lotto_overview` (50 VU) : 잔액+풀 정보+로또 통합 정보 동시 조회 (`@Transactional` 병목 중심)
- `lotto_entries` (50 VU) : 사용자의 이전 참여 내역 조회

---

## 2. 문제 상황 정의 (As-Is)

1. **dashboard의 응답 지연 (9,847ms)**
   - 요청당 23회의 블록체인 노드 RPC 쿼리를 직렬로 호출.
   - 단일 스레드가 대기(Blocking)하는 시간이 길어지며 전체 처리량이 초당 11건 수준으로 떨어짐.
2. **연쇄적인 DB 커넥션 풀 고갈 (lotto 80%~95% Fail)**
   - dashboard가 제한된 애플리케이션 플랫폼 스레드 자원을 계속 잡아먹으면서, lotto API들마저 DB 트랜잭션을 획득하고 RPC를 대기하는 도중 타임아웃 500 에러 발생.

---

## 3. 개선 과정 및 변경 사항

### Phase 1: Baseline (순정 코드)
- 어떠한 개선 방식도 적용하지 않은 기존 코딩(RPS: ~34/s).
- 직렬 처리와 무거운 I/O 대기. 전 API 5~9초의 레이턴시와 함께 치명적인 실패율 관측.

### Phase 2: RPC HTTP 커넥션 풀
- Apache HttpClient 5 기반의 TCP 소켓 재사용 커넥션 풀(200개) 추가.
- 매번 연결하는 오버헤드 감소. 하지만 23회의 순차적 병목은 해결되지 않아 효과 미미 (-6.5%).

### Phase 3: 가상 스레드 + 병렬 처리 (Cache OFF)
- **변화점**: `CompletableFuture.supplyAsync()`를 활용해 dashboard의 `getRecentBlocks(10)` 메서드 내부 로직을 병렬 호출로 변경. lotto API들도 다수 RPC를 `allOf`로 묶어 동시 호출. `application-local.yml` 내 `spring.threads.virtual.enabled: true` 적용.
- **핵심 목표**: 캐시 변수를 제거한 상태에서 "순수 I/O 병렬화와 가상 스레드의 경량 스위칭"이 스레드/풀 고갈을 얼마나 통제하는지 관측.
- **효과**: **1000 VU라는 거대한 트래픽에도 HikariPool 고갈(500 에러) 0% 달성.** (경쟁 및 큐잉 제거 성공) dashboard p95 1.2s 기록.

### Phase 4: 가상 스레드 + 병렬 처리 + Redis 캐시 ON
- **변화점**: 기존 `@Cacheable` 어노테이션(불변 데이터 10분, 대시보드 구조 3초 TTL)을 더하여 캐시 레이어 복구.
- **핵심 목표**: 캐시를 통해 RPC 단일 호출량 자체를 근본적으로 소거(0회)하면서, 트래픽 유입에 따라 가장 이상적으로 최적화된 극한 성능 확인.

---

## 4. 최종 성능 측정 결과 (1000 VU)

> k6를 통해 1000 VU를 동시다발적으로 요청한 최종 결과입니다.

| 지표 | Phase 1 (Baseline) | Phase 3 (Virtual Thread, Cache OFF) | Phase 4 (Virtual Thread, Cache ON) | 개선 혜택 |
|---|---|---|---|---|
| 전체 실패율 (Error) | **21.3%** | 0.00% | **0.00%** | **유실 제로** 달성 |
| dashboard p95 | 4,925ms | 1,250ms | **1,007ms** | **-79.5%** 시간 단축 |
| lotto_overview p95 | 5,393ms | 1,350ms | **1,265ms** | **-76.5%** 시간 단축 |
| lotto_entries p95 | 8,178ms | 908ms | **793ms** | **-90.3%** 시간 단축 |

*(※ Phase 4의 dashboard avg(산술평균)는 **127ms**, lotto_entries는 **265ms**를 기록하였습니다. p95 수치는 k6 램핑(ramping) 및 초기 캐시 콜드 스타트로 인한 상위 지연 시간이 5% 내에 반영된 수치입니다.)*

---

## 5. 결론 및 러닝 포인트

1. **블로킹 I/O와 가상 스레드(Virtual Thread)의 상관관계**:
   웹 애플리케이션의 핵심 병목은 '스레드가 API 응답이나 DB 락을 기다리는 유휴 상태'에서 발생합니다. 기존 플랫폼 스레드는 200개 상한선과 무거운 OS 자원 점유로 한계가 명확했지만, **가상 스레드를 활용하여 스레드가 블로킹되어도 JVM이 이를 Unmount 한 뒤 다른 스레드를 즉시 실행하도록 유도**하여 서버의 동시성(Throughput)을 폭발적으로 끌어올릴 수 있었습니다.
2. **병렬 처리(CompletableFuture)의 효용**:
   블록 10건을 직렬로 1초씩 10초를 기다리던 것을, 한 번에 던져 1초 만에 10건을 모두 받는 구조로 개편하여 **HikariPool의 커넥션 점유 대기 시간을 획기적으로 줄였습니다**. 
3. **가장 빠른 코드는 네트워크 바깥으로 나가지 않는 코드다 (Redis 캐싱)**:
   가상 스레드가 처리량을 방어했다면, Redis Cache는 **처리 비용 자체를 0원**으로 만들었습니다. 블록의 속성인 '수정 불가(Immutable)'를 캐시 설계의 근거로 삼은 것이 유효한 아키텍처 선택이었습니다.
