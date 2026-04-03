/**
 * Higher-load DB read probe for cache effectiveness.
 *
 * stages:
 *   30s -> 5000 VU
 *   120s hold 5000
 *   30s -> 7500 VU
 *   120s hold 7500
 *   30s -> 10000 VU
 *   120s hold 10000
 *   30s -> 0 VU
 */

import http from 'k6/http';
import { check, sleep } from 'k6';
import { SharedArray } from 'k6/data';
import { Trend, Rate, Counter } from 'k6/metrics';

const wallets = new SharedArray('wallets', function () {
    return JSON.parse(open('../fixtures/test-wallets.json'));
});

const BASE_URL = __ENV.BASE_URL || 'http://localhost:13000';
const RAMP_DURATION = __ENV.RAMP_DURATION || '30s';
const HOLD_DURATION = __ENV.HOLD_DURATION || '120s';
const COOL_DOWN_DURATION = __ENV.COOL_DOWN_DURATION || '30s';

const dbReadTtfb = new Trend('db_read_ttfb', true);
const dbReadDuration = new Trend('db_read_duration', true);
const dbReadSuccessDuration = new Trend('db_read_success_duration', true);
const dbReadErrorRate = new Rate('db_read_error_rate');
const dbReadControlledRejectRate = new Rate('db_read_controlled_reject_rate');
const dbReadTimeoutRate = new Rate('db_read_timeout_rate');
const dbReadSuccessCount = new Counter('db_read_success_count');

export const options = {
    scenarios: {
        db_read_probe_cache_high_vu: {
            executor: 'ramping-vus',
            startVUs: 0,
            stages: [
                { duration: RAMP_DURATION, target: 5000 },
                { duration: HOLD_DURATION, target: 5000 },
                { duration: RAMP_DURATION, target: 7500 },
                { duration: HOLD_DURATION, target: 7500 },
                { duration: RAMP_DURATION, target: 10000 },
                { duration: HOLD_DURATION, target: 10000 },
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
