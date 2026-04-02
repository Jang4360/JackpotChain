/**
 * Narrow DB Read probe test for the failure cliff.
 *
 * 목적:
 *   - DB Read 시나리오의 한계 구간을 3000 / 3500 / 4000 / 4500 VU로 좁혀서 본다.
 *   - 기존 db_read_* 메트릭 이름을 유지해 Grafana / k6 summary 비교를 쉽게 한다.
 *
 * 기본 스테이지:
 *   20s -> 3000 VU
 *   90s hold 3000
 *   20s -> 3500 VU
 *   90s hold 3500
 *   20s -> 4000 VU
 *   90s hold 4000
 *   20s -> 4500 VU
 *   90s hold 4500
 *   20s -> 0 VU
 *
 * 총 소요 시간:
 *   - 7분 20초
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
import { Trend, Rate, Counter } from 'k6/metrics';

const wallets = new SharedArray('wallets', function () {
    return JSON.parse(open('../fixtures/test-wallets.json'));
});

const BASE_URL = __ENV.BASE_URL || 'http://localhost:13000';
const RAMP_DURATION = __ENV.RAMP_DURATION || '20s';
const HOLD_DURATION = __ENV.HOLD_DURATION || '90s';
const COOL_DOWN_DURATION = __ENV.COOL_DOWN_DURATION || '20s';

const dbReadTtfb = new Trend('db_read_ttfb', true);
const dbReadDuration = new Trend('db_read_duration', true);
const dbReadSuccessDuration = new Trend('db_read_success_duration', true);
const dbReadErrorRate = new Rate('db_read_error_rate');
const dbReadControlledRejectRate = new Rate('db_read_controlled_reject_rate');
const dbReadTimeoutRate = new Rate('db_read_timeout_rate');
const dbReadSuccessCount = new Counter('db_read_success_count');

export const options = {
    scenarios: {
        db_read_probe_narrow_test: {
            executor: 'ramping-vus',
            startVUs: 0,
            stages: [
                { duration: RAMP_DURATION, target: 3000 },
                { duration: HOLD_DURATION, target: 3000 },
                { duration: RAMP_DURATION, target: 3500 },
                { duration: HOLD_DURATION, target: 3500 },
                { duration: RAMP_DURATION, target: 4000 },
                { duration: HOLD_DURATION, target: 4000 },
                { duration: RAMP_DURATION, target: 4500 },
                { duration: HOLD_DURATION, target: 4500 },
                { duration: COOL_DOWN_DURATION, target: 0 },
            ],
            gracefulRampDown: '30s',
        },
    },
    thresholds: {
        db_read_success_duration: ['p(95)<3000'],
        db_read_timeout_rate: ['rate<0.05'],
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
    const isControlledReject = res.status === 503;
    const responseError = String(res.error || '').toLowerCase();
    const isTimeout = res.status === 0
        || responseError.includes('timeout')
        || responseError.includes('deadline');

    dbReadTtfb.add(res.timings.waiting);
    dbReadDuration.add(res.timings.duration);
    dbReadErrorRate.add(res.status !== 200);
    dbReadControlledRejectRate.add(isControlledReject);
    dbReadTimeoutRate.add(isTimeout);
    if (ok) {
        dbReadSuccessDuration.add(res.timings.duration);
        dbReadSuccessCount.add(1);
    }

    sleep(1);
}
