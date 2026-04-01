import http from 'k6/http';
import { check, sleep } from 'k6';

export const options = {
    scenarios: {
        external_io_test: {
            executor: 'ramping-vus',
            startVUs: 0,
            stages: [
                { duration: '30s', target: __ENV.K6_VUS || 2000 }, // 30초 상승
                { duration: '2m', target: __ENV.K6_VUS || 2000 },  // 2분 지속
                { duration: '10s', target: 0 },
            ],
        },
    },
    thresholds: {
        http_req_failed: ['rate<0.01'],
        http_req_duration: ['p(95)<5000'],
    },
};

const BASE_URL = __ENV.BASE_URL || 'http://localhost:13000';

export default function () {
    const res = http.get(`${BASE_URL}/api/v1/blockchain/dashboard?limit=1`);

    check(res, {
        'status is 200': (r) => r.status === 200,
    });

    sleep(1);
}
