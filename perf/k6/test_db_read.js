/**
 * DB Read 성능 테스트
 *
 * 대상 API: GET /v1/wallet/{address}/activities?size=20
 *
 * 선정 이유:
 *   - WalletService.getActivities() 는 walletActivityRepository 조회만 수행
 *   - jackpotChainRpcClient 호출이 전혀 없는 순수 DB 읽기
 *   - 커서 기반 페이지네이션으로 실제 서비스 패턴과 일치
 *
 * 사전 조건:
 *   - perf/fixtures/test-wallets.json 에 accessToken 갱신 완료
 *     (python3 perf/setup/refresh_tokens.py --base-url http://localhost:8091)
 *   - 각 지갑에 wallet_activity 레코드 다수 존재
 *     (확인: SELECT COUNT(*) FROM wallet_activity;)
 *
 * 결과 요약 (k6 summary) 에서 확인할 수 있는 커스텀 메트릭:
 *   - db_read_ttfb      : 서버 처리 시간 (DB 쿼리 대기 포함). 높으면 쿼리가 느리거나 커넥션 풀 대기.
 *   - db_read_duration  : 전체 응답 시간 (네트워크 왕복 포함)
 *   - db_read_error_rate: 전체 실패율 (5xx + 타임아웃)
 *   - db_read_5xx_rate  : 서버 에러율. HikariCP 커넥션 타임아웃(500) 신호.
 */

import http from 'k6/http';
import { check, sleep } from 'k6';
import { SharedArray } from 'k6/data';
import { Trend, Rate } from 'k6/metrics';

const wallets = new SharedArray('wallets', function () {
    return JSON.parse(open('../fixtures/test-wallets.json'));
});

const BASE_URL = __ENV.BASE_URL || 'http://localhost:13000';

// ── 커스텀 메트릭 ──────────────────────────────────────────────
// Trend: k6 summary에서 avg / p(50) / p(90) / p(95) / p(99) / min / max 출력
// Rate : k6 summary에서 비율(%) 출력

// TTFB(Time To First Byte) = res.timings.waiting
//   → 서버가 요청을 받은 후 첫 바이트를 보내기까지의 시간
//   → DB 쿼리 실행 시간 + HikariCP 커넥션 대기 시간이 여기에 반영된다
const dbReadTtfb     = new Trend('db_read_ttfb',      true);

// 전체 응답 시간 (TCP 연결 + 요청 전송 + 서버 처리 + 수신)
const dbReadDuration = new Trend('db_read_duration',  true);

// 에러 구분: 원인 파악을 위해 전체 / 5xx / 비정상 응답을 분리
const dbReadErrRate  = new Rate('db_read_error_rate'); // 전체 실패 (비 200)
const dbRead5xxRate  = new Rate('db_read_5xx_rate');   // 서버 에러 (HikariCP 고갈 등)

export const options = {
    scenarios: {
        db_read_test: {
            executor: 'ramping-vus',
            startVUs: 0,
            // 한 번의 실행으로 1000 → 10000 VU까지 자동 증가
            // 각 "유지(hold)" 구간(3m)에서 해당 VU 수의 안정적인 지표를 수집한다
            stages: [
                { duration: '30s', target: 1000  }, // 워밍업
                { duration: '3m',  target: 1000  }, // 1000 VU 관측
                { duration: '1m',  target: 2000  },
                { duration: '3m',  target: 2000  }, // 2000 VU 관측
                { duration: '1m',  target: 4000  },
                { duration: '3m',  target: 4000  }, // 4000 VU 관측
                { duration: '1m',  target: 7000  },
                { duration: '3m',  target: 7000  }, // 7000 VU 관측
                { duration: '1m',  target: 10000 },
                { duration: '3m',  target: 10000 }, // 10000 VU 관측
                { duration: '1m',  target: 0     }, // 쿨다운
            ],
            gracefulRampDown: '30s',
        },
    },
    thresholds: {
        // 기준: 전체 테스트 통합 (구간별 분석은 Grafana 또는 JSON 출력으로)
        http_req_failed:   ['rate<0.05'],
        http_req_duration: ['p(95)<3000'],
        db_read_error_rate: ['rate<0.05'],
        db_read_5xx_rate:   ['rate<0.02'],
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

    // 메트릭 기록
    dbReadTtfb.add(res.timings.waiting);       // 서버 처리 시간 (DB 쿼리 대기)
    dbReadDuration.add(res.timings.duration);  // 전체 응답 시간
    dbReadErrRate.add(res.status !== 200);
    dbRead5xxRate.add(res.status >= 500);

    sleep(1);
}
