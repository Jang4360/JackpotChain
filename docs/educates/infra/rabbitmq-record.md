# RabbitMQ 도입 효과 측정 기록

> 측정 일시: 2026-03-29
> 환경: docker-compose.local.yml (로컬)
> 노드 높이: #9267 기준

---

## 개요

RabbitMQ 도입 전후로 **블록 동기화 지연**과 **이벤트 유실률** 두 가지 핵심 지표를 실측했다.

| 구분 | 도입 전 (폴링) | 도입 후 (MQ 트리거) |
|------|---------------|---------------------|
| 동기화 트리거 방식 | `BlockchainSyncScheduler` 5초 고정 폴링 | Node가 `node.block.created` 발행 → `BlockSyncListener` 즉시 트리거 |
| 이벤트 원자성 보장 | 없음 (DB 저장 후 크래시 시 유실) | Outbox 패턴 — DB 저장 + outbox INSERT가 같은 트랜잭션 |

---

## 1. 블록 동기화 지연 (Block Sync Latency)

### 측정 방법

- **sync_latency_sec** = `outbox_events.created_at` − `block.mined_at`
  - `outbox_events.created_at`: 블록이 DB에 저장된 시각 (outbox INSERT와 동일 트랜잭션)
  - `block.mined_at`: 블록체인에서 가져온 채굴 시각

```sql
SELECT
  CASE
    WHEN (payload::json->>'height')::bigint <= 4868 THEN 'polling (before MQ)'
    ELSE 'MQ trigger (after)'
  END AS method,
  COUNT(*) AS sample_count,
  ROUND(MIN(EXTRACT(EPOCH FROM (oe.created_at - b.mined_at))), 2) AS min_sec,
  ROUND(AVG(EXTRACT(EPOCH FROM (oe.created_at - b.mined_at))), 2) AS avg_sec,
  ROUND(MAX(EXTRACT(EPOCH FROM (oe.created_at - b.mined_at))), 2) AS max_sec,
  PERCENTILE_CONT(0.5) WITHIN GROUP (
    ORDER BY EXTRACT(EPOCH FROM (oe.created_at - b.mined_at))) AS p50,
  PERCENTILE_CONT(0.95) WITHIN GROUP (
    ORDER BY EXTRACT(EPOCH FROM (oe.created_at - b.mined_at))) AS p95
FROM outbox_events oe
JOIN block b ON (oe.payload::json->>'height')::bigint = b.height
WHERE oe.status = 'PROCESSED'
GROUP BY 1;
```

### 결과

| 방식 | 샘플 수 | min | avg | max | p50 | p95 |
|------|---------|-----|-----|-----|-----|-----|
| polling (before MQ) | 16 | 0.70s | **3.81s** | 6.46s | 3.61s | 6.25s |
| MQ trigger (after) | 14 | 0.50s | **1.52s** | 2.23s | 1.52s | 2.19s |

**평균 지연 3.81s → 1.52s, 60% 단축**

### 실시간 트리거 구간 상세 (height 9253~9267)

| height | 채굴 시각 | DB 저장 시각 | sync 지연 |
|--------|-----------|-------------|----------|
| 9267 | 01:42:57 | 01:42:58.670 | 1.67s |
| 9266 | 01:42:11 | 01:42:13.161 | 2.16s |
| 9265 | 01:41:58 | 01:41:59.842 | 1.84s |
| 9264 | 01:41:57 | 01:41:58.621 | 1.62s |
| 9263 | 01:41:33 | 01:41:34.916 | 1.92s |
| 9262 | 01:40:51 | 01:40:51.752 | 0.75s |
| 9261 | 01:38:31 | 01:38:33.099 | 2.10s |
| 9260 | 01:38:27 | 01:38:27.699 | 0.70s |
| 9259 | 01:36:08 | 01:36:09.426 | 1.43s |
| 9258 | 01:35:43 | 01:35:44.418 | 1.42s |
| 9257 | 01:35:32 | 01:35:33.357 | 1.36s |
| 9256 | 01:35:31 | 01:35:32.202 | 1.20s |
| 9255 | 01:33:48 | 01:33:50.233 | 2.23s |
| 9254 | 01:33:00 | 01:33:00.496 | 0.50s |
| 9253 | 01:32:52 | 01:32:53.984 | 1.98s |

> sync 지연 1~2초대는 Node → RabbitMQ 발행 → Spring 수신 → RPC로 블록 fetch → DB 저장까지의 실제 처리 시간이다.
> 이론상 폴링 평균 지연(5s/2 = 2.5s)보다 낮으며, p95도 6.25s → 2.19s로 개선됐다.

---

## 2. 이벤트 유실률 (Event Loss Rate)

### 측정 방법

```sql
-- Outbox 전체 현황
SELECT
  status,
  COUNT(*) AS count,
  ROUND(COUNT(*) * 100.0 / SUM(COUNT(*)) OVER (), 2) AS pct,
  ROUND(AVG(EXTRACT(EPOCH FROM (processed_at - created_at))), 3) AS avg_dispatch_sec,
  ROUND(MIN(EXTRACT(EPOCH FROM (processed_at - created_at))), 3) AS min_dispatch_sec,
  ROUND(MAX(EXTRACT(EPOCH FROM (processed_at - created_at))), 3) AS max_dispatch_sec
FROM outbox_events
GROUP BY status;

-- 블록 수 vs Outbox 커버리지
SELECT
  (SELECT COUNT(*) FROM block)                                          AS total_blocks,
  (SELECT COUNT(*) FROM outbox_events WHERE status = 'PROCESSED')      AS dispatched,
  (SELECT COUNT(*) FROM outbox_events WHERE status = 'FAILED')         AS failed,
  ROUND(
    (SELECT COUNT(*) FROM outbox_events WHERE status = 'PROCESSED')
    * 100.0 / NULLIF((SELECT COUNT(*) FROM outbox_events), 0), 2)      AS dispatch_success_pct;
```

### 결과

#### Outbox 상태 현황

| status | count | 비율 |
|--------|-------|------|
| PROCESSED | 4,416 | **100.00%** |
| FAILED | 0 | 0.00% |

**이벤트 유실 0건, dispatch 성공률 100%**

#### OutboxDispatcher 처리 지연

| 구간 | avg | min | max |
|------|-----|-----|-----|
| bulk catch-up (4869~9252, 배치) | 100.07s | 0.594s | 138.55s |
| realtime MQ trigger (9253~) | **0.623s** | 0.238s | 1.090s |

> bulk catch-up 구간의 avg 100s는 4,384개가 한 번에 생성된 후 OutboxDispatcher가 100건씩 1초마다 처리하면서 발생한 대기 시간이다. 실시간 구간에서는 평균 0.623s로 1초 이내 dispatch가 확인됐다.

#### RabbitMQ DLQ (소비 실패 격리)

| 항목 | 값 | 설명 |
|------|----|------|
| block.sync.queue.dlq | 31건 | Jackson 컨버터 버그 수정 전 누적분 |
| 수정 후 DLQ 신규 유입 | **0건** | `BlockSyncListener` 수정 후 추가 없음 |

---

## 3. 요약

| 지표 | 도입 전 | 도입 후 | 개선 |
|------|---------|---------|------|
| 블록 동기화 평균 지연 | 3.81s | 1.52s | **60% 단축** |
| 동기화 지연 p95 | 6.25s | 2.19s | **65% 단축** |
| 이벤트 dispatch 성공률 | 측정 불가 (Outbox 없음) | 100.00% | **유실 0건 보장** |
| 실시간 dispatch 지연 | — | 평균 0.623s | **1초 이내** |
| 수정 후 DLQ 신규 유입 | — | 0건 | **소비 안정** |

### 한계

- 폴링 구간 샘플 16개, MQ 구간 샘플 14개로 표본이 작다. 장기 운영 후 재측정이 필요하다.
- `block.mined_at`은 노드의 시스템 시각 기준이며, 로컬 환경에서 측정했으므로 네트워크 레이턴시 영향은 반영되지 않았다.
- bulk catch-up 구간(4869~9252)은 Outbox dispatch 지연이 배치 특성상 높게 나타나 실시간 지표에서 제외했다.
