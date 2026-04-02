/**
 * I/O (외부 RPC 호출) 성능 테스트
 *
 * 대상 API: GET /v1/blockchain/dashboard?limit=1
 *
 * 캐시 동작:
 *   @Cacheable("dashboard", TTL=3s)
 *   - 캐시 히트: RPC 없이 즉시 반환 → ttfb 수십 ms
 *   - 캐시 미스: RPC 5회 실행 → ttfb 수백 ms ~ 수 초
 *   - VU가 높을수록 TTL 3s 내에 더 많은 미스가 발생하므로 부하가 선형으로 증가
 *
 * 결과 요약 (k6 summary) 에서 확인할 수 있는 커스텀 메트릭:
 *   - io_ttfb          : 서버 처리 시간. 높으면 RPC 대기 중. (캐시 미스 비율에 비례)
 *                        값이 낮으면 거의 캐시 히트 → Redis 효과가 지배적임을 의미.
 *   - io_duration      : 전체 응답 시간
 *   - io_connect_time  : TCP 연결 시간. 높으면 HTTP 커넥션 풀(RPC 클라이언트) 고갈.
 *                        Phase 2에서 커넥션 풀 적용 전후 차이가 여기서 드러난다.
 *   - io_error_rate    : 전체 실패율
 *   - io_5xx_rate      : 서버 에러율. 스레드 포화 또는 RPC 타임아웃 신호.
 */

import http from 'k6/http';
import { check, sleep } from 'k6';
import { Trend, Rate } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:13000';

// ── 커스텀 메트릭 ──────────────────────────────────────────────

// TTFB: 서버 처리 시간 (RPC 대기 시간이 반영됨)
// 캐시 히트 시 수십ms, 미스 시 수백ms~수초
// p95 가 높으면 → 캐시 미스 + RPC 직렬 대기가 누적되는 것
const ioTtfb        = new Trend('io_ttfb',         true);

// 전체 응답 시간
const ioDuration    = new Trend('io_duration',     true);

// TCP 연결 시간: 값이 크면 → HTTP 커넥션 풀이 고갈되어 TCP 핸드셰이크를 새로 맺는 중
// Phase 2 (Apache HttpClient 커넥션 풀 적용) 전후를 비교하는 핵심 지표
const ioConnectTime = new Trend('io_connect_time', true);

const ioErrRate     = new Rate('io_error_rate');   // 전체 실패
const io5xxRate     = new Rate('io_5xx_rate');     // 서버 에러 (스레드 포화, RPC 타임아웃)

export const options = {
    scenarios: {
        external_io_test: {
            executor: 'ramping-vus',
            startVUs: 0,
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
        http_req_failed:  ['rate<0.05'],
        http_req_duration: ['p(95)<5000'],
        io_error_rate:    ['rate<0.05'],
        io_5xx_rate:      ['rate<0.02'],
    },
};

export default function () {
    const res = http.get(
        `${BASE_URL}/v1/blockchain/dashboard?limit=1`,
        { timeout: '15s' }
    );

    const ok = check(res, { 'status 200': (r) => r.status === 200 });

    ioTtfb.add(res.timings.waiting);
    ioDuration.add(res.timings.duration);
    ioConnectTime.add(res.timings.connecting);
    ioErrRate.add(!ok);
    io5xxRate.add(res.status >= 500);

    sleep(1);
}
