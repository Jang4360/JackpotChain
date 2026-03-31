# ERD 기록 문서

> 최종 수정일: 2026-03-31
> 기준 문서: [docs/reviews/erd.md](/Users/jangjooyoon/Desktop/JooYoon/ssafy/S14P21E202/docs/reviews/erd.md)

## 이 문서의 목적

이 문서는 기록용/프롬프트용 참조 문서에서 오래된 ERD 가정을 계속 인용하지 않도록, 현재 구현 기준 핵심 저장 구조를 짧게 요약한 문서다.

## 현재 구현 저장 구조

- PostgreSQL 테이블
  - `wallet`
  - `auth_refresh_session`
  - `block`
  - `transaction`
  - `wallet_activity`
  - `lotto_entry`
  - `jackpot_pool`
  - `lotto_ranking`
  - `learning_progress`
  - `learning_badge`
  - `learning_reward`
  - `learning_report`
  - `outbox_events`
- Redis 키/캐시
  - `auth:challenge:{challengeId}`
  - `lotto:idem:{idempotencyKey}`
  - `rpc:fallback:{method}`
  - Spring cache `blockHash`, `block`, `dashboard`

## 핵심 정정 사항

- 노드 -> 백엔드 블록 수신은 Spring HTTP webhook이 아니라 RabbitMQ 소비로 구현되어 있다.
- 실제 수신 경로는 `node.block.created` -> `block.sync.queue` -> `BlockSyncListener` -> `syncToTip()`이다.
- `jackpot_pool`은 `balance_jack`, `total_entries`, `total_winners`, `last_synced_height`, `updated_at`를 저장한다.
- `learning_*`와 `outbox_events`는 실제 스키마에 존재한다.
- 지갑 잔액과 UTXO는 PostgreSQL에 저장하지 않는다.

## API별 저장 요약

| API 범주 | 즉시 PostgreSQL 저장 | 즉시 Redis 저장 | 지연 반영 read model |
| --- | --- | --- | --- |
| auth challenge | 없음 | 있음 | 없음 |
| auth verify / refresh / logout | 있음 | challenge 갱신/삭제만 있음 | 없음 |
| wallet create | 있음 | 없음 | 없음 |
| exchange submit | 없음 | 없음 | API는 즉시 RPC 제출, read model만 나중에 반영 |
| lotto commit | 없음 | 있음 | API는 즉시 RPC 제출, read model만 나중에 반영 |
| lotto claim | 없음 | 없음 | API는 즉시 RPC 제출, read model만 나중에 반영 |
| learning write API | 있음 | 없음 | 없음 |

## 관계 요약

```text
wallet -> auth_refresh_session
wallet -> wallet_activity
wallet -> lotto_entry
wallet -> lotto_ranking
wallet -> learning_progress
wallet -> learning_badge
wallet -> learning_reward
wallet -> learning_report

block -> transaction
transaction -> wallet_activity
transaction -> lotto_entry
lotto_entry -> lotto_ranking
```

실제 컬럼과 제약, 구현상 주의사항은 [docs/reviews/erd.md](/Users/jangjooyoon/Desktop/JooYoon/ssafy/S14P21E202/docs/reviews/erd.md)를 기준으로 본다.
