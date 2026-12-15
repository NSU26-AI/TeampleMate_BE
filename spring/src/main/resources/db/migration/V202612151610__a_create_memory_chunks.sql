-- 회의 기억 검색(RAG)용 청크 테이블 (A096 search_memory, 이슈 #91 Task 9).
-- 확정된 회의록의 결정(DECISION)과 그 근거 발언(UTTERANCE)을 임베딩해 같은 PostgreSQL의 pgvector에 둔다
-- (CLAUDE.md 2절: Chroma 대신 pgvector). A 도메인 테이블이며 B가 착수했다.

-- pgvector 확장. 이미 있으면 통과한다(테스트 이미지는 pgvector/pgvector)
create extension if not exists vector;

create table memory_chunks (
    id              bigint generated always as identity primary key,
    room_id         bigint       not null
        constraint fk_memory_chunks_room references rooms (id),
    meeting_id      bigint       not null
        constraint fk_memory_chunks_meeting references meetings (id),
    source_type     varchar(20)  not null
        constraint ck_memory_chunks_source_type check (source_type in ('DECISION', 'UTTERANCE')),
    -- DECISION이면 decisions.id, UTTERANCE이면 utterances.id. 두 테이블을 가리키므로 FK는 걸지 않는다
    source_id       bigint       not null,
    text            text         not null,
    -- 색인할 때의 meeting_minutes.version. 확정 뒤 근거가 바뀌어도 그 시점의 기억을 구분해 둔다
    version         integer      not null
        constraint ck_memory_chunks_version check (version >= 1),
    -- 이 벡터를 만든 임베딩 모델. 모델이 다르면 벡터를 서로 비교할 수 없어 검색은 같은 모델만 대상으로 한다
    embedding_model varchar(100) not null,
    -- 차원은 고정하지 않는다(모델마다 다르다). 검색은 embedding_model로 걸러 같은 차원끼리만 비교한다
    embedding       vector       not null,
    created_at      timestamptz  not null default now(),
    constraint uq_memory_chunks unique (meeting_id, source_type, source_id, version)
);

-- 검색은 항상 방으로 먼저 거르고, 재색인은 회의 단위로 지운다
create index idx_memory_chunks_room_meeting on memory_chunks (room_id, meeting_id);
