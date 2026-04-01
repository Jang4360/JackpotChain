import http from 'k6/http';
import { check, sleep } from 'k6';
import { SharedArray } from 'k6/data';

// 사전에 prepare_wallets.py로 생성된 지갑 로드
const wallets = new SharedArray('wallets', function () {
    return JSON.parse(open('../fixtures/test-wallets.json'));
});

export const options = {
    scenarios: {
        db_read_test: {
            executor: 'ramping-vus',
            startVUs: 0,
            stages: [
                { duration: '30s', target: __ENV.K6_VUS || 2000 }, // 30초에 걸쳐 점진적으로 2000명 투입
                { duration: '2m', target: __ENV.K6_VUS || 2000 },  // 2000명을 2분 유지
                { duration: '10s', target: 0 },                    // 10초간 종료
            ],
        },
    },
    thresholds: {
        http_req_failed: ['rate<0.01'],
        http_req_duration: ['p(95)<2000'],
    },
};

const BASE_URL = __ENV.BASE_URL || 'http://localhost:13000';

export default function () {
    const wallet = wallets[Math.floor(Math.random() * wallets.length)];

    // DB Read 중심 API: 로터리 참여 내역 조회
    const res = http.get(`${BASE_URL}/v1/lotto/entries?address=${wallet.address}&page=0&size=20`, {
        headers: {
            'Authorization': `Bearer ${wallet.accessToken}`,
        },
    });

    check(res, {
        'status is 200':    (r) => r.status === 200,
        'status is 401':    (r) => r.status === 401,
        'status is 500':    (r) => r.status === 500,
        'timeout (no res)': (r) => r.status === 0,
    });

    sleep(1);
}
