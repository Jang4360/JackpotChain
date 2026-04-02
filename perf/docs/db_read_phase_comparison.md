# DB Read 단계별 측정 기록

## 1. 목적

`GET /v1/wallet/{address}/activities` 경로에 대해 아래 순서로 측정 결과를 누적 기록한다.

1. baseline
2. overload control 적용
3. application scale-out

이 문서는 각 단계별 결과를 같은 기준으로 비교하기 위한 작업 문서다.

비교 기준은 아래 4축으로 고정한다.

- 성공 `200` 처리량
- 성공 요청 `p95`
- controlled reject `503` 비율
- timeout 비율

## 2. Phase 0: Baseline 측정 결과

### 2.1 실행 조건

- backend direct k6
- `DB max_connections = 150`
- `Hikari max pool size = 90`
- `WALLET_ACTIVITIES_OVERLOAD_ENABLED = false`
- 단일 Spring 인스턴스

### 2.2 k6 요약

- 전체 요청 수: `382,375`
- 성공 요청 수: `298,762`
- 성공률: `78.13%`
- 실패율: `21.86%`
- 성공 처리량: `648.12 req/s`
- 성공 요청 `p95`: `3.83s`
- controlled reject `503` 비율: `0.00%`
- timeout 비율: `1.87%`

### 2.3 Grafana 관측

- `Wallet Activities Overload Reject Rate`
  - 데이터 없음
  - overload guard가 꺼져 있으므로 정상
- `HikariCP Active vs Max`
  - active가 장시간 `90/90`에 붙음
- `HikariCP Pending Connections`
  - 대기 커넥션이 대부분 구간에서 `1000 ~ 3000` 수준으로 큼
- `Wallet Activities Success p95`
  - 대체로 `3.0 ~ 3.5s`, 피크는 `4s+`
- `DB Read Response Rate by Status`
  - `200`은 대체로 `600 ~ 900 req/s`
  - `500`은 대체로 `100 ~ 250 req/s`
  - `503`은 사실상 없음
- `Container CPU Usage`
  - 약 `150 ~ 170%`
- `Host core 대비 CPU 점유율`
  - 약 `38 ~ 42%`
- `HTTP Request Throughput`
  - 총 처리량은 대체로 `850 ~ 950 req/s` 부근에서 plateau

## 3. 이전 분석과의 비교

기존 [`db_read_analysis.md`](./db_read_analysis.md)의 최신 narrow probe 기준 요약은 아래와 같았다.

- `db_read_5xx_rate = 0.00%`
- `db_read_error_rate = 6.04%`
- 성공 요청 `p95 = 2.06s`
- 실패 유형은 timeout 중심
- `4000 VU` 이후 약 1분 뒤 오류 시작

이번 baseline은 그 결과보다 나빠졌다.

| 항목 | 기존 분석 | 이번 baseline | 해석 |
|---|---:|---:|---|
| 총 실패율 | `6.04%` | `21.86%` | 확실히 악화 |
| 성공 요청 `p95` | `2.06s` | `3.83s` | 지연 증가 |
| controlled reject `503` | 없음 | 없음 | fail-fast 미적용 상태와 일치 |
| timeout 비율 | timeout 중심 | `1.87%` | timeout만이 주 실패 원인은 아님 |
| 비정상 응답 형태 | 거의 timeout | `500` 다수 + 일부 timeout | 실패 양상이 달라짐 |

## 4. 이번 baseline의 핵심 해석

### 4.1 확정적으로 말할 수 있는 것

1. 현재 baseline의 주된 실패는 `503`이 아니다.
2. 현재 baseline의 주된 실패는 `timeout`만도 아니다.
3. 실제 실패의 큰 비중은 `500` 응답으로 보인다.
4. 애플리케이션은 CPU를 끝까지 태우기 전에 Hikari 대기열이 먼저 크게 불어난다.
5. 즉 현재 단일 인스턴스 병목은 "DB 쿼리 자체"보다는 "커넥션 획득 대기 + 앱 계층 처리 정체" 쪽에 더 가깝다.

### 4.2 왜 이렇게 해석하는가

- k6에서 `controlled_reject_503 = 0%`
- k6에서 `timeout_rate = 1.87%`
- 그런데 전체 실패율은 `21.86%`
- Grafana에서는 같은 시점에 `500` 응답이 `100 ~ 250 req/s` 수준으로 계속 발생

즉 실패율 대부분은 `503`도 아니고 `timeout`도 아닌 **서버 내부 오류(500)** 로 해석하는 것이 현재 관측과 가장 잘 맞는다.

### 4.3 Hikari / CPU / Throughput을 함께 보면

- Hikari active는 거의 계속 max에 붙어 있다.
- pending은 `1000+` 수준으로 길게 유지된다.
- CPU는 `150 ~ 170%` 수준에서 plateau한다.
- 전체 throughput도 `850 ~ 950 req/s` 부근에서 크게 더 못 올라간다.

이 조합은 "CPU를 더 쓸 수 없어서 바로 죽는다"기보다는, **요청 다수가 커넥션 대기나 내부 블로킹 구간에서 묶여 유효 처리량이 늘지 않는 상태**에 가깝다.

즉 현재 baseline에서는 아래 흐름이 의심된다.

1. 동시성 증가
2. Hikari active가 max 90에 고정
3. pending 대기열 확대
4. 일부 요청은 오래 대기
5. 일부는 timeout
6. 일부는 서버 내부 예외로 500 반환
7. 결과적으로 성공 처리량은 제한되고 성공 `p95`는 악화

## 5. 왜 이전 문서보다 더 나빠졌는가

현재 데이터만으로 확정할 수 없는 부분은 있지만, 아래 두 가지는 유력하다.

### 5.1 이번 baseline은 "현재 코드 기준 baseline"이다

이번 baseline은 과거 `db_read_analysis.md`를 만들던 시점의 코드와 완전히 같은 상태가 아닐 수 있다.

즉:

- 같은 인프라 설정이어도
- 코드, 데이터 양, 사전 준비 상태, 주변 리소스 사용량이 달라지면
- baseline은 달라질 수 있다.

따라서 이번 결과는 **앞으로 진행할 overload / application scale-out 비교의 기준선**으로 보는 것이 맞다.

### 5.2 현재는 timeout-only 패턴이 아니라 500이 섞여 있다

기존 문서는 "5xx는 사라지고 timeout만 남았다"는 상태였지만, 이번 baseline은 Grafana 상에서 `500` 응답이 분명히 보인다.

즉 현재는 이전보다 다음 문제가 더 강하게 나타난다.

- 대기열 누적으로 인한 지연
- 일부 요청의 timeout
- 포화 상태에서의 서버 내부 오류

## 6. 현재 단계에서 가장 중요한 추가 확인

이번 baseline은 "성능이 떨어졌다"는 사실은 분명하지만, **500의 구체 원인**은 로그 확인이 필요하다.

다음 확인이 필요하다.

1. `22:58 ~ 23:05` 구간의 `jc-spring-dev` 애플리케이션 로그 확인
2. `500` 발생 시 대표 stack trace 분류
3. DB 로그에 lock / connection wait / cancel / timeout 관련 흔적이 있는지 확인

현재 우선순위는 아래와 같다.

- `500`의 대표 예외 유형 확인
- overload control 적용 후 `500`이 `503` 또는 timeout 감소로 전환되는지 비교
- 그 다음 application scale-out에서 `pending`과 성공 처리량이 얼마나 개선되는지 확인

## 6.1 baseline 로그 확인 결과

로그 확인 결과, 이번 baseline의 `500` 원인은 거의 확정되었다.

대표 로그:

- `HikariPool-1 - Connection is not available, request timed out after 5119ms`
- `total=90, active=90, idle=0, waiting=1184`
- `CannotCreateTransactionException: Could not open JPA EntityManager for transaction`
- `Caused by: JDBCConnectionException`
- `Caused by: SQLTransientConnectionException`

즉 흐름은 아래와 같다.

1. 요청이 컨트롤러에 진입
2. `@Transactional` 시작 시점에 JPA가 JDBC 커넥션을 얻으려 함
3. Hikari pool이 이미 `active=90`, `idle=0` 상태라 커넥션을 즉시 못 줌
4. waiting queue가 `1100+`까지 밀린 상태에서 약 `5.1s` 대기
5. Hikari acquisition timeout 발생
6. Spring이 `CannotCreateTransactionException`으로 감쌈
7. GlobalExceptionHandler에서 unhandled exception으로 처리되어 `500` 응답 반환

따라서 이번 baseline의 주 실패는 "DB 쿼리가 오래 실행되어 timeout"이 아니라, **트랜잭션 시작 전에 JDBC 커넥션 자체를 얻지 못해 발생한 서버 내부 오류**다.

### 6.2 왜 k6에서는 timeout보다 500이 더 많게 보였는가

k6 클라이언트 timeout은 `10s`였고, Hikari acquisition timeout은 약 `5.1s`였다.

즉:

- 서버는 `10s`를 넘겨서 아무 응답도 못 준 것이 아니라
- 약 `5s` 후 내부 예외를 일으키고 `500`을 반환했다

그래서 k6 기준으로는 timeout보다 `500` 실패가 훨씬 많이 잡힌 것이다.

이 해석은 다음 관측과 정확히 맞는다.

- `db_read_timeout_rate = 1.87%`
- 전체 실패율 `21.86%`
- Grafana에서 `500` 응답이 지속적으로 관측

### 6.3 이번 baseline이 의미하는 것

현재 baseline의 직접 병목은 아래 두 가지다.

1. Hikari pool max 90 고정 상태에서의 connection acquisition saturation
2. acquisition timeout이 `500`으로 표면화되는 예외 처리 경로

즉 이번 단계에서 overload control이 해야 하는 역할은 명확하다.

- waiting queue가 수천으로 커지기 전에 요청을 조기에 거절
- `CannotCreateTransactionException` 기반의 uncontrolled `500`을 줄임
- 일부 실패를 controlled `503`으로 전환
- 성공 요청의 `p95`와 처리량을 보호

## 7. 다음 단계 비교 포인트

### 7.1 Phase 1: Overload Control

다음 측정에서 좋아져야 하는 것:

- `db_read_timeout_rate` 감소
- `500` 응답 감소
- `db_read_controlled_reject_rate`는 생길 수 있지만 과도하지 않을 것
- 성공 `p95` 안정화
- Hikari pending peak 감소

주의:

- overload 단계는 성공률 100%를 목표로 보기보다, **통제되지 않은 500/timeout을 통제된 실패로 바꾸는지**를 먼저 본다.

### 7.2 Phase 2: Application Scale-out

다음 측정에서 좋아져야 하는 것:

- 성공 `200` 처리량 증가
- 성공 요청 `p95` 추가 개선
- Hikari active/pending 경쟁 완화
- CPU가 단일 인스턴스보다 더 고르게 분산

## 8. 현재 결론

이번 baseline은 이전 문서보다 분명히 나쁘다. 다만 이 결과는 "fail-fast가 문제를 만들었다"는 의미가 아니라, **현재 코드/데이터/환경 기준에서 overload 적용 전 baseline 자체가 이미 더 나빠져 있는 상태**를 보여준다.

따라서 다음 비교 기준은 아래처럼 잡는 것이 맞다.

1. 이번 문서를 Phase 0 baseline으로 사용
2. overload control 적용 결과를 같은 4축으로 비교
3. 그 다음 application scale-out 결과를 같은 4축으로 비교

이 순서로 가야 각 단계의 효과를 분리해서 해석할 수 있다.

## 9. Overload 1차 재실행 무효 결과

### 9.1 관측 요약

다음 overload 실행은 비교 대상에서 제외한다.

- 성공 요청 수: `0`
- 실패율: `100%`
- controlled reject `503`: `0%`
- timeout 비율: `0%`
- 평균 응답시간: 약 `102ms`
- Grafana 상 Hikari active/pending 거의 `0`
- Grafana 상 응답 상태는 사실상 `401` 단일 상태로 관측

### 9.2 왜 무효 실행인가

이 결과는 overload control 동작 결과와 전혀 맞지 않는다.

- overload가 실제로 동작했다면 `503`이 보여야 한다.
- DB read 경로를 실제로 탔다면 Hikari active/pending이 올라가야 한다.
- 하지만 이번 실행은 `503 = 0`, `timeout = 0`, `Hikari active/pending = 0`이다.

즉 요청이 DB read 진입 전에 인증 단계에서 대부분 차단된 것이다.

### 9.3 가장 유력한 원인

가장 유력한 원인은 **access token 만료**다.

근거:

- 현재 access token 만료 시간은 `900000 ms = 15분`
- baseline 실행만 약 `7분 40초`
- 그 후 재배포, 컨테이너 재기동, 로그 확인, overload 실행까지 합치면 15분을 넘기기 쉽다
- 그 경우 k6는 같은 fixture의 만료된 토큰으로 계속 요청하고, 서버는 `401`을 빠르게 반환한다

즉 "지갑을 안 만들어서"라기보다, **토큰이 만료되어 인증 필터에서 컷된 실행**일 가능성이 훨씬 높다.

### 9.4 재실행 전 필수 절차

overload 재실행 전에는 아래를 다시 수행해야 한다.

1. 토큰 재발급
2. 샘플 1건 `200` 확인
3. 그 다음 k6 실행

명령:

```bash
cd ~/deploy-repo
source venv/bin/activate

python3 perf/setup/refresh_tokens.py \
  --base-url http://localhost:8091 \
  --fixture perf/fixtures/test-wallets.json
```

검증:

```bash
ADDR=$(jq -r '.[0].address' perf/fixtures/test-wallets.json)
TOKEN=$(jq -r '.[0].accessToken' perf/fixtures/test-wallets.json)

curl -i \
  -H "Authorization: Bearer $TOKEN" \
  "http://127.0.0.1:8091/v1/wallet/$ADDR/activities?size=20"
```

여기서 `HTTP/1.1 200`이 확인된 뒤에만 다음 k6를 실행해야 한다.

## 10. Phase 1: Overload Control 결과

### 10.1 실행 조건

- `WALLET_ACTIVITIES_OVERLOAD_ENABLED = true`
- `WALLET_ACTIVITIES_OVERLOAD_ACTIVE_THRESHOLD_RATIO = 1.0`
- `WALLET_ACTIVITIES_OVERLOAD_PENDING_THRESHOLD = 100`
- `WALLET_ACTIVITIES_OVERLOAD_CLOSE_ACTIVE_THRESHOLD_RATIO = 0.85`
- `WALLET_ACTIVITIES_OVERLOAD_CLOSE_PENDING_THRESHOLD = 20`
- `WALLET_ACTIVITIES_OVERLOAD_MIN_OPEN_MILLIS = 1000`
- `WALLET_ACTIVITIES_OVERLOAD_RETRY_AFTER_SECONDS = 1`

### 10.2 k6 요약

- 전체 요청 수: `717,651`
- 성공 요청 수: `51,432`
- 성공률: `7.16%`
- 실패율: `92.83%`
- 성공 처리량: `111.57 req/s`
- 성공 요청 `p95`: `2.32s`
- controlled reject `503` 비율: `92.83%`
- timeout 비율: `0.00%`

### 10.3 Grafana 관측

- `Wallet Activities Overload Reject Rate`
  - 대체로 `1500 req/s` 안팎으로 지속
- `DB Read Response Rate by Status`
  - `503`이 지배적
  - `500`은 사실상 사라짐
  - `200`은 소량만 유지
- `HikariCP Active vs Max`
  - `0 -> 90 -> 0 -> 90` 형태의 sawtooth 반복
- `HikariCP Pending Connections`
  - 열릴 때마다 `1000+`까지 튀고 다시 내려감
- `Wallet Activities Success p95`
  - 대체로 `2s` 전후, 피크는 약 `3.7s`
- `Container CPU Usage`
  - 약 `180%` 전후

### 10.4 해석

이번 결과는 "overload control이 망가졌다"기보다는, **현재 임계값이 너무 공격적이라 gate가 너무 빨리 열리는 상태**로 해석하는 것이 맞다.

좋아진 점:

- baseline의 uncontrolled `500`이 사실상 사라졌다
- timeout도 `0%`로 떨어졌다
- 성공 요청 `p95`는 baseline `3.83s -> 2.32s`로 개선되었다

나빠진 점:

- 성공 처리량이 baseline `648.12 req/s -> 111.57 req/s`로 크게 감소했다
- controlled reject `503`이 `92.83%`까지 올라 availability가 과도하게 희생되었다

즉 현재 overload 설정은 **안정성은 확보했지만, 너무 많은 요청을 일찍 잘라 처리량을 과도하게 잃은 상태**다.

### 10.5 왜 실패율이 이렇게 높은가

직접 원인은 아래와 같다.

1. baseline에서 이미 pending이 `1000 ~ 3000`까지 올라가는 구간이 있었다
2. 그런데 overload open 조건은 `pending >= 100`이다
3. 즉 실제 실패가 본격화되기 훨씬 전에 gate가 열린다
4. gate가 열리면 `min-open-millis = 1000` 동안 요청을 계속 `503`으로 거절한다
5. cooldown이 끝나면 잠시 gate가 닫히고 대량 요청이 다시 유입되며, 곧바로 `active=90`, `pending=100+` 조건을 다시 만족한다
6. 그 결과 `0 -> 90 -> 0` 형태의 flap이 반복되고, 대부분 요청이 `503`으로 잘린다

즉 이번 실패율 `92.83%`는 "서버가 죽어서"가 아니라, **admission control이 현재 부하 수준에 비해 너무 앞단에서 동작하기 때문**이다.

### 10.6 왜 k6나 애플리케이션 로그에 실패 로그가 많이 안 보이는가

- 이번 실패의 대부분은 예외 기반 `500`이 아니라, 의도적으로 반환한 `503`이다
- `WalletActivitiesOverloadedException`은 정상적인 제어 흐름으로 처리되므로, unhandled exception처럼 ERROR 로그가 쏟아지지 않는다
- 따라서 실패는 로그보다 아래 지표에서 확인하는 것이 맞다
  - `db_read_controlled_reject_rate`
  - `Wallet Activities Overload Reject Rate`
  - `DB Read Response Rate by Status`

### 10.7 현재 단계 결론

현재 overload 1차 설정은 **정책 방향은 맞지만 임계값이 과도하게 빡세다.**

결론:

- `500`과 timeout을 줄인 점은 긍정적
- 하지만 availability 손실이 너무 커서 현재 설정은 채택 불가

### 10.8 다음 튜닝 추천

다음 실험은 아래처럼 완화하는 것이 맞다.

1. `WALLET_ACTIVITIES_OVERLOAD_PENDING_THRESHOLD`를 `100`에서 크게 올린다
2. `close-pending-threshold`도 함께 올린다
3. 나머지 값은 우선 유지하고, 성공 처리량 회복 여부를 본다

1차 추천값:

- `WALLET_ACTIVITIES_OVERLOAD_PENDING_THRESHOLD = 1200`
- `WALLET_ACTIVITIES_OVERLOAD_CLOSE_PENDING_THRESHOLD = 200`
- `WALLET_ACTIVITIES_OVERLOAD_MIN_OPEN_MILLIS = 1000` 유지
- `WALLET_ACTIVITIES_OVERLOAD_ACTIVE_THRESHOLD_RATIO = 1.0` 유지

추천 근거:

- baseline에서 실제 uncontrolled failure는 `pending 100`이 아니라 `1000+` 구간에서 발생했다
- 따라서 open 기준을 `100`으로 두면 너무 이르게 차단한다
- 다음 단계는 "위험 구간 직전"에서만 gate가 열리도록 늦추는 방향이 맞다

## 11. Phase 1-2: Overload 2차 튜닝 결과

### 11.1 실행 조건

- `WALLET_ACTIVITIES_OVERLOAD_ENABLED = true`
- `WALLET_ACTIVITIES_OVERLOAD_ACTIVE_THRESHOLD_RATIO = 1.0`
- `WALLET_ACTIVITIES_OVERLOAD_PENDING_THRESHOLD = 1200`
- `WALLET_ACTIVITIES_OVERLOAD_CLOSE_ACTIVE_THRESHOLD_RATIO = 0.85`
- `WALLET_ACTIVITIES_OVERLOAD_CLOSE_PENDING_THRESHOLD = 200`
- `WALLET_ACTIVITIES_OVERLOAD_MIN_OPEN_MILLIS = 1000`
- `WALLET_ACTIVITIES_OVERLOAD_RETRY_AFTER_SECONDS = 1`

### 11.2 k6 요약

- 전체 요청 수: `678,193`
- 성공 요청 수: `195,322`
- 성공률: `28.80%`
- 실패율: `71.19%`
- 성공 처리량: `423.77 req/s`
- 성공 요청 `p95`: `1.91s`
- controlled reject `503` 비율: `71.19%`
- timeout 비율: `0.00%`

### 11.3 baseline / overload 1차 / overload 2차 비교

| 항목 | baseline | overload 1차 | overload 2차 |
|---|---:|---:|---:|
| 성공 처리량 | `648.12 req/s` | `111.57 req/s` | `423.77 req/s` |
| 성공 요청 p95 | `3.83s` | `2.32s` | `1.91s` |
| controlled reject 503 | `0%` | `92.83%` | `71.19%` |
| timeout 비율 | `1.87%` | `0%` | `0%` |
| 주 실패 형태 | `500 + 일부 timeout` | 거의 전부 `503` | 대부분 `503` |

### 11.4 해석

2차 튜닝은 1차보다 확실히 나아졌다.

- 성공 처리량이 `111.57 -> 423.77 req/s`로 회복
- 성공 요청 `p95`도 `2.32s -> 1.91s`로 추가 개선
- timeout은 계속 `0%`
- uncontrolled `500`도 사실상 사라짐

하지만 baseline과 비교하면 여전히 한계가 분명하다.

- 성공 처리량은 baseline `648.12 req/s`보다 낮다
- 대부분 요청은 여전히 `503`으로 거절된다

즉 현재 단일 인스턴스 + overload 조합은 **안정성은 확보했지만, 절대 처리량을 늘리지는 못한 상태**다.

### 11.5 왜 성공률이 여전히 30% 미만인가

가장 중요한 이유는 **제공 부하가 단일 인스턴스가 안정적으로 수용할 수 있는 양보다 훨씬 크기 때문**이다.

현재 해석은 아래와 같다.

1. `4500 VU` 부하에서는 앱이 처리 가능한 동시성 한계를 지속적으로 초과한다
2. gate를 늦춰도 결국 Hikari active는 max 90에 자주 붙는다
3. pending도 여전히 `1000 ~ 2000` 구간을 반복한다
4. 그 상태에서 `500`을 내지 않으려면 상당수 요청을 `503`으로 잘라야 한다

즉 이번 `71.19%` 실패율은 "설정이 완전히 잘못됐다"기보다는, **단일 인스턴스 기준 절대 수용량을 넘어선 부하를 bounded failure로 버티는 결과**다.

### 11.6 왜 성공률만 보면 더 나빠 보일 수 있는가

fail-fast가 들어가면 실패 응답이 빨라진다.

그 결과:

- 전체 `http_reqs/s`는 baseline보다 더 높게 나올 수 있다
- 하지만 그중 큰 비중이 빠른 `503`이면 성공률은 낮아진다

그래서 overload 단계는 "성공률" 하나로만 보면 안 되고, 아래를 함께 봐야 한다.

- 성공 처리량
- 성공 요청 p95
- `500`/timeout 제거 여부
- controlled reject 비율

### 11.7 현재 판단

현재 2차 튜닝은 다음 의미를 가진다.

- "500/timeout 제거"라는 목표는 달성
- "단일 인스턴스에서 높은 성공 처리량 유지"는 미달성

즉 overload control은 **서비스 보호 장치로는 유효**하지만, **용량 확장 수단은 아니다.**

### 11.8 다음 단계 추천

이 시점에서는 overload만 더 미세조정하기보다, 계획대로 **application scale-out 단계로 넘어가는 것이 맞다.**

이유:

- 지금도 CPU는 약 `190%`로 높고
- Hikari active는 자주 max에 붙고
- pending도 반복적으로 커진다
- 단일 인스턴스의 처리 한계가 이미 드러났다

즉 다음 개선은 "더 늦게 자를까"보다, **백엔드 인스턴스를 2대로 나눠 실제 처리량을 늘리는 것**이 더 효과적일 가능성이 크다.
