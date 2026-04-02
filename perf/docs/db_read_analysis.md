# DB Read 성능 테스트 분석

## 1. 목적

`GET /v1/wallet/{address}/activities` API에 대해 동시 접속 부하를 단계적으로 증가시키면서 다음을 확인했다.

- DB 조회 쿼리 자체가 병목인지
- HikariCP 커넥션 풀 설정이 병목인지
- 특정 VU 이상에서 어떤 형태로 장애가 시작되는지
- 현재 단일 인스턴스 기준으로 안전 구간과 위험 구간이 어디인지

이번 문서는 최신 재실험 결과까지 반영한 최종 정리본이다.

## 2. 테스트 환경

### 애플리케이션 / 인프라

- Spring Boot 백엔드: `jc-spring-dev`
- PostgreSQL: `jc-postgresql-dev`
- 부하도구: `grafana/k6`
- 모니터링: Prometheus + Grafana + cAdvisor

### EC2 CPU 스펙

`lscpu` 기준:

- vCPU: 4
- Core(s) per socket: 4
- Thread(s) per core: 1
- Socket(s): 1
- 모델: `Intel(R) Xeon(R) CPU E5-2686 v4 @ 2.30GHz`

즉 현재 dev 환경은 **4 vCPU 단일 인스턴스** 기준이다.

## 3. 관측 지표

DB Read 시나리오에서 주로 본 지표는 아래와 같다.

- `DB Read Response Rate by Status`
- `HikariCP Active vs Max`
- `HikariCP Pending Connections`
- `HikariCP Acquire Duration p95`
- `Container CPU Usage (jc-spring-dev)`
- `Host core 대비 CPU 점유율`
- `HTTP Request Throughput`

추가로 테스트 중 `docker stats`로 `jc-spring-dev`, `jc-postgresql-dev` 리소스 사용량도 확인했다.

## 4. 쿼리 자체 병목 여부 확인

### 4.1 EXPLAIN ANALYZE 결과

`wallet_activity` 조회 쿼리에 대해 `EXPLAIN (ANALYZE, BUFFERS)`를 수행했다.

확인 결과:

- `Index Scan using idx_wallet_activity_wallet_created_at`
- 인덱스 조건: `wallet_address`
- 정렬 기준: `created_at DESC`
- 실행 시간: `0.063 ms`

### 4.2 인덱스 구조

`wallet_activity` 테이블에는 아래 인덱스가 존재했다.

- `idx_wallet_activity_wallet_created_at (wallet_address, created_at DESC)`

이는 `/activities` 조회 패턴과 정확히 맞는 인덱스다.

### 4.3 왜 "빠르다"고 판단했는가

이번 테스트에서 "단일 조회가 빠르다"는 판단 기준은 아래와 같다.

- `Seq Scan`이 아니라 `Index Scan`을 사용한다.
- 실행 시간이 **1 ms보다 훨씬 작은 수준**이다.
- 정렬을 위해 별도 대규모 `Sort`가 발생하지 않는다.
- 공유 버퍼 hit 수가 매우 작아 I/O 부담이 크지 않다.

실측값 `0.063 ms`는 DB 단일 조회 관점에서 매우 짧은 시간이다. 따라서 현재 dev 데이터셋 기준으로는 **쿼리 실행시간 자체가 1차 병목이라고 보기 어렵다.**

### 4.4 주의사항

현재 dev DB의 `wallet_activity` 데이터는 많지 않았다. 즉 이번 확인은 "활동이 매우 많은 지갑" 기준 검증은 아니며, **현재 dev 데이터 기준으로 쿼리/인덱스 구조에는 뚜렷한 문제가 없다**는 의미로 해석하는 것이 맞다.

## 5. 1차 문제: `DB 100 / Hikari 100`

초기 설정은 아래와 같았다.

- PostgreSQL `max_connections = 100`
- HikariCP max pool size = `100`

이 조합은 잘못된 설정이었다.

### 5.1 왜 문제인가

- DB 전체 최대 세션 수와 애플리케이션 풀 최대 세션 수가 사실상 동일했다.
- 앱 부하가 올라가면 JDBC 커넥션이 DB 세션을 거의 모두 점유할 수 있었다.
- 이 경우 관리용 접속(`psql`)이나 여유 세션이 남지 않는다.

### 5.2 실제 관측된 현상

부하 구간에서 다음이 발생했다.

- `FATAL: sorry, too many clients already`
- Hikari active가 max에 붙음
- Hikari pending이 수천 개까지 증가
- acquire p95가 수 초까지 증가
- 5xx 발생
- request timeout 발생

즉 초기 상태의 1차 병목은 **DB 세션 고갈 + 커넥션 획득 대기 폭증**이었다.

## 6. 1차 개선: `DB 150 / Hikari 90`

설정을 아래처럼 조정했다.

- PostgreSQL `max_connections = 150`
- HikariCP max pool size = `90`

의도는 다음과 같다.

- DB 세션 여유 슬롯 확보
- 앱이 DB 세션 전체를 독점하지 않도록 제한
- 관리용/관측용 연결 여지 확보

### 6.1 개선 효과

이 조정 이후:

- `too many clients already`가 사라졌다.
- 5xx가 사라졌다.
- Hikari pending / acquire가 이전보다 크게 완화되었다.

즉 **DB 세션 고갈 문제는 유의미하게 개선되었다.**

## 7. 최신 Narrow Probe 결과 (`3000 / 3500 / 4000 / 4500`)

### 7.1 관측 시점

- `17:06:50`에 `4000 VU` 도달
- `17:07:50`부터 timeout 에러 발생 시작

즉 `4000 VU`에 도달한 뒤 약 1분이 지나면서 오류가 본격적으로 발생했다.

### 7.2 k6 결과

- `db_read_5xx_rate = 0.00%`
- `db_read_error_rate = 6.04%`
- `http_req_failed = 6.04%`
- `http_req_duration p95 = 4.62s`
- `http_req_duration avg = 1.54s`
- 성공 응답 기준 `p95 = 2.06s`
- 실패 유형은 **전부 timeout**

### 7.3 Grafana 관측

오류 시작 시점 전후로 다음이 보였다.

- `DB Read Response Rate by Status`
  - 200 응답 처리량은 유지되다가 4000 VU 구간 이후 감소
  - 500 응답은 거의 없음
- `HikariCP Active vs Max`
  - active가 자주 max 90에 근접
- `HikariCP Pending Connections`
  - 대기 커넥션이 간헐적으로 증가
- `HikariCP Acquire Duration p95`
  - 0에서 약 `0.06 ~ 0.1s` 수준으로 상승
- `Container CPU Usage (jc-spring-dev)`
  - 약 `200%` 수준 지속
- `Host core 대비 CPU 점유율`
  - 약 `50%` 수준

추가로, **오류 발생 시점에 여러 앱 메트릭 패널에서 값이 잠시 끊기는 현상**이 보였다. 이는 과부하 시점에 `/actuator/prometheus` scrape가 제때 응답하지 못해 발생한 **스크레이프 공백 가능성**으로 해석할 수 있다.

## 8. 최신 결과 해석

이번 최신 결과는 이전 결론과 방향이 같다. 다만 상태가 조금 개선된 형태다.

### 8.1 이전과 같은 점

- `4000 VU 이상은 여전히 위험 구간`
- 병목은 여전히 **쿼리 실행시간 자체**가 아니라
  - 동시성 한계
  - 커넥션 대기
  - 전체 처리량 부족
  에 가깝다.

### 8.2 이전과 달라진 점

- 초기 설정에서는 5xx와 DB 세션 고갈이 직접 발생했다.
- 조정 후에는 5xx가 사라졌다.
- 그러나 `4000 ~ 4500 VU` 구간에서 **timeout 기반 실패**가 남아 있다.

즉 병목 양상은 아래처럼 바뀌었다.

1. 이전: DB 세션 고갈 + 5xx
2. 현재: DB 세션 고갈은 완화, 그러나 과부하 시 전체 처리 지연으로 timeout 발생

## 9. 최종 결론

### 9.1 확정 가능한 결론

- 현재 dev 데이터 기준으로 `/activities` 조회 쿼리 자체는 병목이 아니다.
- 인덱스 구성은 정상이다.
- 단일 조회 실행시간은 매우 짧다.
- 초기 설정 `DB 100 / Hikari 100`은 잘못된 설정이었다.
- `DB 150 / Hikari 90`으로 조정하자 5xx와 DB 세션 고갈 문제는 완화되었다.
- 하지만 `4000 VU 이상`에서는 timeout이 발생하며 안정적으로 처리하지 못한다.

### 9.2 안전 구간 / 위험 구간

- 안전 구간: 보수적으로 `3500 VU 이하`
- 경계 구간: `4000 VU`
- 위험 구간: `4000 VU 이상`

즉 현재 단일 인스턴스 기준으로는 **4000 이상 동시 접속을 안정적으로 처리하기 어렵다.**

## 10. 개선 방향

현재 상태에서 "커넥션 풀만 더 키우는 것"은 최선의 해결책이 아니다. 이미 `DB 150 / Hikari 90`으로 세션 고갈은 완화되었고, 그 이후에는 **전체 처리량 한계**가 더 분명히 드러났다.

우선순위는 아래와 같다.

### 10.1 1순위: 과부하 제어(Backpressure / Fail-Fast)

#### 개념

Backpressure는 시스템이 처리할 수 있는 양보다 더 많은 요청이 들어올 때, 무한정 받아서 내부 큐를 키우는 대신 **초기에 요청을 제한하거나 빠르게 거절해서 시스템 전체가 무너지지 않게 하는 방식**이다.

예를 들면:

- DB 대기열이 일정 수준을 넘으면 바로 실패 처리
- 응답을 오래 끌지 말고 429/503 등으로 조기 반환
- 내부 큐 길이 상한 설정

#### 기대 효과

- timeout 대량 발생 방지
- tail latency 악화 완화
- 전체 서비스 붕괴 대신 부분적 거절로 안정성 확보

#### 적용 예시

- connection timeout을 너무 길게 두지 않기
- 특정 대기열 길이 이상이면 fail-fast
- API gateway / LB 차원 rate limiting

### 10.2 2순위: 수평 확장(Horizontal Scaling)

#### 개념

수평 확장은 애플리케이션 인스턴스를 1대가 아니라 여러 대로 늘려 요청을 분산 처리하는 방식이다.

예:

- `jc-spring-dev` 1대 -> 2대 이상
- 로드밸런서로 요청 분산

#### 기대 효과

- 애플리케이션 CPU 부담 분산
- 각 인스턴스별 Hikari 대기 감소 가능
- 단일 인스턴스 처리량 한계 상향

#### 주의점

- DB는 여전히 공유 자원이므로 앱만 늘려도 DB가 새 병목이 될 수 있다.
- 따라서 DB 세션 수, replica 여부, read 전략을 같이 봐야 한다.

### 10.3 3순위: Read Replica

#### 개념

조회 트래픽을 메인 DB가 아닌 읽기 전용 복제본으로 분산하는 방법이다.

#### 기대 효과

- read 부하를 별도 DB로 분산
- 메인 DB의 쓰기/트랜잭션 부담 감소

#### 적합한 경우

- read가 대부분이고 write보다 조회 비중이 훨씬 높은 경우

### 10.4 4순위: PgBouncer

#### 개념

PgBouncer는 PostgreSQL 앞단에서 커넥션 풀링을 담당하는 프록시다. 애플리케이션이 직접 PostgreSQL 세션을 많이 여는 대신, PgBouncer가 커넥션 재사용을 최적화한다.

#### 기대 효과

- PostgreSQL 세션 수 압박 완화
- 짧은 쿼리 다량 처리 시 커넥션 관리 효율 개선

#### 주의점

- 모든 병목을 해결하는 도구는 아니다.
- 쿼리 자체가 느리거나 앱 CPU가 부족하면 한계가 있다.

### 10.5 5순위: 캐시(Short TTL Cache)

#### 개념

자주 조회되는 응답을 짧은 시간 동안 캐시에 저장해 동일 조회를 DB까지 보내지 않는 방식이다.

#### 기대 효과

- DB read 감소
- 응답시간 단축
- 동시성 증가 시 read pressure 완화

#### 적합한 경우

- 동일 지갑 활동 내역 조회가 반복되는 경우
- 실시간성 요구가 수 초 단위 캐시를 허용하는 경우

### 10.6 6순위: Pool / max_connections 미세 조정

#### 개념

- Hikari max pool size
- PostgreSQL max_connections

를 소폭 조정해 가장 효율적인 조합을 찾는 방식이다.

#### 왜 최우선이 아닌가

- 이미 `100/100 -> 150/90` 조정으로 세션 고갈은 개선되었다.
- 그 이후에도 `4000+`에서 timeout이 발생한다.
- 즉 더 큰 풀만으로는 근본 해결이 어렵다.

#### 권장 방향

- 과도한 증설은 피한다.
- 소폭 조정만 실험적으로 검토한다.

## 11. 권장 액션

### 단기

1. 현재 단일 인스턴스 기준 운영 상한을 `3500 VU 이하`로 본다.
2. 과부하 시 fail-fast / backpressure 전략을 우선 도입한다.
3. timeout이 아니라 빠른 실패로 전환해 서비스 붕괴를 방지한다.

### 중기

1. Spring 애플리케이션 수평 확장 검토
2. 필요 시 read replica 또는 PgBouncer 도입 검토
3. 반복 조회가 많다면 short TTL cache 검토

### 장기

1. 실제 운영 데이터셋 기준으로 read 패턴 재검증
2. 캐시 전략, replica, rate limiting을 포함한 전체 read 아키텍처 재설계

## 12. 한 줄 요약

현재 DB Read 병목은 **쿼리 실행시간 문제가 아니라, 4 vCPU 단일 인스턴스 환경에서 4000 VU 이상 부하 시 발생하는 동시성 한계와 전체 처리량 부족**이다. `DB 150 / Hikari 90` 조정으로 DB 세션 고갈과 5xx는 완화되었지만, **4000 VU 이상에서는 여전히 timeout 기반 실패가 발생하므로 과부하 제어와 수평 확장이 다음 우선순위다.**
