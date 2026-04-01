# Goal

`BE-ssatto` 구현 코드를 기준으로 백엔드 교육 문서와 ERD 문서를 다시 작성해, 오래된 설계 가정이 아니라 현재 실제 동작을 문서에 반영한다.

# Scope

- [application.md](/Users/jangjooyoon/Desktop/JooYoon/ssafy/S14P21E202/docs/educates/backend/application.md) 수정
- [erd.md](/Users/jangjooyoon/Desktop/JooYoon/ssafy/S14P21E202/docs/reviews/erd.md) 수정
- [docs/records/erd.md](/Users/jangjooyoon/Desktop/JooYoon/ssafy/S14P21E202/docs/records/erd.md) 정합성 보정
- 문서 범위:
  - API별 블록체인 노드 RPC 호출
  - API별 PostgreSQL 저장/조회
  - API별 Redis 사용
  - 메시지 큐 기반 블록 동기화 경로
  - 엔티티 및 Flyway 기준 실제 스키마

# Reference Specs

- [AGENTS.md](/Users/jangjooyoon/Desktop/JooYoon/ssafy/S14P21E202/AGENTS.md)
- `BE-ssatto`의 controller, service, repository, entity, migration
- Redis, RabbitMQ, RPC 관련 설정 클래스

# Impacted Layers

- 문서만 변경
- 애플리케이션 코드 및 설정은 변경하지 않음

# Failure Points

- 실제 구현되지 않은 webhook 흐름을 문서화하는 실수
- direct RPC 조회와 DB read model 조회를 혼동하는 실수
- Redis 사용처를 auth challenge만으로 축소하는 실수
- MQ 소비 경로와 outbox 발행 경로를 섞어 쓰는 실수
- 엔티티/마이그레이션과 맞지 않는 컬럼을 ERD에 남기는 실수

# Implementation Steps

1. 컨트롤러 기준으로 공개 API를 확인한다.
2. 서비스와 RPC 클라이언트를 따라가며 API별로 다음을 정리한다.
   - 어떤 RPC 메서드를 호출하는지
   - 어떤 DB 테이블을 읽거나 쓰는지
   - 어떤 Redis 키/캐시를 사용하는지
   - MQ 소비 또는 outbox 발행이 개입되는지
3. 엔티티와 Flyway를 대조해 실제 스키마를 확정한다.
4. 위 내용을 기준으로 문서를 재작성한다.
5. 수정된 문서를 다시 코드와 대조해 불일치를 제거한다.

# Test Checklist

- 문서에 적은 API가 실제 controller에 존재하는지 확인
- 문서에 적은 RPC 메서드명이 `JackpotChainHttpRpcClient`와 일치하는지 확인
- 문서에 적은 테이블/컬럼이 entity 또는 migration에 존재하는지 확인
- 블록 수신 경로가 webhook이 아니라 RabbitMQ 소비로 적혀 있는지 확인

# Observability Checklist

- MQ 소비 경계와 DLQ 동작을 문서에 반영
- Redis fallback cache가 응답 동작에 미치는 영향 반영
- outbox -> RabbitMQ 발행 경로 반영

# Done Criteria

- 문서에서 구현되지 않은 Spring HTTP webhook 설명이 제거됨
- 관련 API가 RPC, DB, Redis, MQ 기준으로 명확히 분류됨
- ERD가 실제 스키마와 일치함
- 남아 있는 구현 한계가 문서에 명시됨
