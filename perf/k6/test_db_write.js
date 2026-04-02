/**
 * DB Write 성능 테스트
 *
 * 대상 API: POST /v1/wallet (grantOnboardingReward 없음 → RPC 호출 없는 순수 DB INSERT)
 *
 * 주의:
 *   현재 주소 생성 방식(randomString)은 JackpotChain Base58Check 형식을 따르지 않아
 *   isValidAddress() 검증에서 400을 반환할 수 있다.
 *   pull 이후 perf/fixtures/write-wallets.json 이 추가된다면 해당 fixture 를 우선 사용한다.
 *   400 응답이 전체 오류의 대부분이면 → 주소 형식 문제 (fixture 교체 필요)
 *   500 응답이 전체 오류의 대부분이면 → HikariCP 커넥션 풀 고갈 또는 DB INSERT 경합
 *
 * 결과 요약 (k6 summary) 에서 확인할 수 있는 커스텀 메트릭:
 *   - db_write_ttfb     : 서버 처리 시간. 높으면 트랜잭션 커밋 지연 또는 커넥션 대기.
 *   - db_write_duration : 전체 응답 시간
 *   - db_write_4xx_rate : 클라이언트 에러율. 주소 검증 실패(400) 등.
 *   - db_write_5xx_rate : 서버 에러율. HikariCP 고갈(500) 신호.
 */

import http from 'k6/http';
import { check, sleep } from 'k6';
import { randomString } from 'https://jslib.k6.io/k6-utils/1.2.0/index.js';
import { Trend, Rate } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:13000';

// ── 커스텀 메트릭 ──────────────────────────────────────────────
const dbWriteTtfb    = new Trend('db_write_ttfb',     true);
const dbWriteDuration = new Trend('db_write_duration', true);

// 4xx / 5xx 를 분리해서 보면 "주소 검증 실패"와 "DB 커넥션 고갈"을 구분할 수 있다
const dbWrite4xxRate = new Rate('db_write_4xx_rate'); // 주소 검증 실패, Bad Request 등
const dbWrite5xxRate = new Rate('db_write_5xx_rate'); // 서버 에러 (HikariCP 타임아웃 등)
const dbWriteErrRate = new Rate('db_write_error_rate'); // 전체 실패

export const options = {
    scenarios: {
        db_write_test: {
            executor: 'ramping-vus',
            startVUs: 0,
            // DB 테이블 팽창 방지를 위해 5000 VU 를 상한으로 운영한다
            // (10000 VU x 3min x 1req/s ≈ 180만 건 INSERT → wallet 테이블 비대화)
            stages: [
                { duration: '30s', target: 1000 }, // 워밍업
                { duration: '3m',  target: 1000 }, // 1000 VU 관측
                { duration: '1m',  target: 2000 },
                { duration: '3m',  target: 2000 }, // 2000 VU 관측
                { duration: '1m',  target: 3000 },
                { duration: '3m',  target: 3000 }, // 3000 VU 관측
                { duration: '1m',  target: 5000 },
                { duration: '3m',  target: 5000 }, // 5000 VU 관측
                { duration: '1m',  target: 0    }, // 쿨다운
            ],
            gracefulRampDown: '30s',
        },
    },
    thresholds: {
        http_req_failed:     ['rate<0.05'],
        http_req_duration:   ['p(95)<3000'],
        db_write_error_rate: ['rate<0.05'],
        db_write_5xx_rate:   ['rate<0.02'],
    },
};

export default function () {
    // pull 이후 write-wallets.json fixture 가 생기면 SharedArray 로 교체한다
    const mockAddress = 'J' + randomString(33, '123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz');

    const res = http.post(
        `${BASE_URL}/v1/wallet`,
        JSON.stringify({
            address:     mockAddress,
            nickname:    `perf-${randomString(5)}`,
            walletColor: 'BLUE',
        }),
        {
            headers: { 'Content-Type': 'application/json' },
            timeout: '10s',
        }
    );

    const ok = check(res, {
        'status 200 or 201': (r) => r.status === 200 || r.status === 201,
    });

    dbWriteTtfb.add(res.timings.waiting);
    dbWriteDuration.add(res.timings.duration);
    dbWriteErrRate.add(!ok);
    dbWrite4xxRate.add(res.status >= 400 && res.status < 500);
    dbWrite5xxRate.add(res.status >= 500);

    sleep(1);
}
