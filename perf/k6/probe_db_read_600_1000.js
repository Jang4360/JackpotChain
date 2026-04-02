/**
 * Focused DB Read probe test.
 *
 * 목적:
 *   - DB Read 시나리오에서 실패가 시작되는 구간(600 / 800 / 900 / 1000 VU)만 좁혀서 본다.
 *   - 기존 test_db_read.js 와 동일한 fixture / metric 이름을 사용해 결과 비교를 쉽게 한다.
 *
 * 기본 스테이지:
 *   30s -> 600 VU
 *   3m  hold 600
 *   30s -> 800 VU
 *   3m  hold 800
 *   30s -> 900 VU
 *   3m  hold 900
 *   30s -> 1000 VU
 *   3m  hold 1000
 *   30s -> 0 VU
 *
 * 환경변수:
 *   BASE_URL            기본값: http://localhost:13000
 *   RAMP_DURATION       기본값: 30s
 *   HOLD_DURATION       기본값: 3m
 *   COOL_DOWN_DURATION  기본값: 30s
 */

import http from 'k6/http';
import { check, sleep } from 'k6';
import { SharedArray } from 'k6/data';
import { Trend, Rate } from 'k6/metrics';

const wallets = new SharedArray('wallets', function () {
    return JSON.parse(open('../fixtures/test-wallets.json'));
});

const BASE_URL = __ENV.BASE_URL || 'http://localhost:13000';
const RAMP_DURATION = __ENV.RAMP_DURATION || '30s';
const HOLD_DURATION = __ENV.HOLD_DURATION || '3m';
const COOL_DOWN_DURATION = __ENV.COOL_DOWN_DURATION || '30s';

const dbReadTtfb = new Trend('db_read_ttfb', true);
const dbReadDuration = new Trend('db_read_duration', true);
const dbReadErrRate = new Rate('db_read_error_rate');
const dbRead5xxRate = new Rate('db_read_5xx_rate');

export const options = {
    scenarios: {
        db_read_probe_test: {
            executor: 'ramping-vus',
            startVUs: 0,
            stages: [
                { duration: RAMP_DURATION, target: 600 },
                { duration: HOLD_DURATION, target: 600 },
                { duration: RAMP_DURATION, target: 800 },
                { duration: HOLD_DURATION, target: 800 },
                { duration: RAMP_DURATION, target: 900 },
                { duration: HOLD_DURATION, target: 900 },
                { duration: RAMP_DURATION, target: 1000 },
                { duration: HOLD_DURATION, target: 1000 },
                { duration: COOL_DOWN_DURATION, target: 0 },
            ],
            gracefulRampDown: '30s',
        },
    },
    thresholds: {
        http_req_failed: ['rate<0.05'],
        http_req_duration: ['p(95)<3000'],
        db_read_error_rate: ['rate<0.05'],
        db_read_5xx_rate: ['rate<0.02'],
    },
};

export default function () {
    const wallet = wallets[__VU % wallets.length];

    const res = http.get(
        `${BASE_URL}/v1/wallet/${wallet.address}/activities?size=20`,
        {
            headers: { Authorization: `Bearer ${wallet.accessToken}` },
            timeout: '10s',
        }
    );

    const ok = check(res, { 'status 200': (r) => r.status === 200 });

    dbReadTtfb.add(res.timings.waiting);
    dbReadDuration.add(res.timings.duration);
    dbReadErrRate.add(res.status !== 200);
    dbRead5xxRate.add(res.status >= 500);

    sleep(1);
}
