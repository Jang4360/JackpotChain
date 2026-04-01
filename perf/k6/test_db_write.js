import http from 'k6/http';
import { check, sleep } from 'k6';
import { randomString } from 'https://jslib.k6.io/k6-utils/1.2.0/index.js';

export const options = {
    scenarios: {
        db_write_test: {
            executor: 'ramping-vus',
            startVUs: 0,
            stages: [
                { duration: '30s', target: __ENV.K6_VUS || 2000 }, // 30초간 점진 상승
                { duration: '2m', target: __ENV.K6_VUS || 2000 },  // 2분 지속
                { duration: '10s', target: 0 },
            ],
        },
    },
    thresholds: {
        http_req_failed: ['rate<0.01'],
        http_req_duration: ['p(95)<3000'],
    },
};

const BASE_URL = __ENV.BASE_URL || 'http://localhost:13000';

export default function () {
    const mockAddress = 'J' + randomString(33, '123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz');

    const payload = JSON.stringify({
        address: mockAddress,
        nickname: `user_${randomString(5)}`,
        walletColor: 'BLUE'
    });

    const res = http.post(`${BASE_URL}/api/v1/wallet`, payload, {
        headers: {
            'Content-Type': 'application/json',
        },
    });

    check(res, {
        'status is 200 or 201': (r) => r.status === 200 || r.status === 201,
    });

    sleep(1);
}
