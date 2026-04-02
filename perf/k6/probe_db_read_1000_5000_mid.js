/**
 * Mid-length DB Read probe test.
 *
 * 목적:
 *   - DB Read 시나리오에서 1000 -> 5000 VU 구간의 실패 시작 지점을 찾는다.
 *   - 긴 stress test(정밀)와 빠른 probe(탐색)의 중간 길이로 운영한다.
 *
 * 기본 스테이지:
 *   20s -> 1000 VU
 *   90s hold 1000
 *   20s -> 2000 VU
 *   90s hold 2000
 *   20s -> 3000 VU
 *   90s hold 3000
 *   20s -> 4000 VU
 *   90s hold 4000
 *   20s -> 5000 VU
 *   90s hold 5000
 *   20s -> 0 VU
 *
 * 총 소요 시간:
 *   - 9분 30초
 *
 * 환경변수:
 *   BASE_URL            기본값: http://localhost:13000
 *   RAMP_DURATION       기본값: 20s
 *   HOLD_DURATION       기본값: 90s
 *   COOL_DOWN_DURATION  기본값: 20s
 */

import http from 'k6/http';
import { check, sleep } from 'k6';
import { SharedArray } from 'k6/data';
import { Trend, Rate } from 'k6/metrics';

const wallets = new SharedArray('wallets', function () {
    return JSON.parse(open('../fixtures/test-wallets.json'));
});

const BASE_URL = __ENV.BASE_URL || 'http://localhost:13000';
const RAMP_DURATION = __ENV.RAMP_DURATION || '20s';
const HOLD_DURATION = __ENV.HOLD_DURATION || '90s';
const COOL_DOWN_DURATION = __ENV.COOL_DOWN_DURATION || '20s';

const dbReadTtfb = new Trend('db_read_ttfb', true);
const dbReadDuration = new Trend('db_read_duration', true);
const dbReadErrRate = new Rate('db_read_error_rate');
const dbRead5xxRate = new Rate('db_read_5xx_rate');

export const options = {
    scenarios: {
        db_read_probe_mid_test: {
            executor: 'ramping-vus',
            startVUs: 0,
            stages: [
                { duration: RAMP_DURATION, target: 1000 },
                { duration: HOLD_DURATION, target: 1000 },
                { duration: RAMP_DURATION, target: 2000 },
                { duration: HOLD_DURATION, target: 2000 },
                { duration: RAMP_DURATION, target: 3000 },
                { duration: HOLD_DURATION, target: 3000 },
                { duration: RAMP_DURATION, target: 4000 },
                { duration: HOLD_DURATION, target: 4000 },
                { duration: RAMP_DURATION, target: 5000 },
                { duration: HOLD_DURATION, target: 5000 },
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
