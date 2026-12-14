-- B 도메인 conversation, agentrun 컨텍스트의 테이블(ERD 3절, 이슈 #28).
--   agent_runs  : 트리거별 에이전트 실행
--   agent_steps : 실행 안의 도구 호출 감사 기록(원본 입출력은 저장하지 않는다)
--   messages    : 팀 대화와 본인 전용 1:1 메시지
--   followups   : 팔로업 질문과 답장(하루 1회 제한)
--
-- 방·팀원(A 도메인), 투표(votes, A 도메인), 승인(proposal_approvals, 아직 없음)을 가리키는 컬럼은
-- FK 없이 bigint로 둔다. ERD는 MySQL 타입이라 PostgreSQL 타입으로 바꿔 적었다. FK의 삭제 규칙은 기본값(삭제 거절)이다.

-- messages가 agent_runs를 가리키므로 실행 테이블을 먼저 만든다
create table agent_runs (
    id                   bigint generated always as identity primary key,
    room_id              bigint       not null,
    trigger_kind         varchar(30)  not null
        constraint ck_agent_runs_trigger_kind
            check (trigger_kind in ('HOURLY', 'REPLY', 'MINUTES_READY', 'VOTE_CLOSED',
                                    'ASSIGNMENT_REJECTED', 'COMPLAINT_BATCH', 'PRE_SUBMISSION')),
    trigger_key          varchar(150) not null,
    status               varchar(30)  not null
        constraint ck_agent_runs_status
            check (status in ('QUEUED', 'RUNNING', 'INTERRUPTED', 'SUCCEEDED', 'FAILED', 'LIMITED')),
    visibility           varchar(20)  not null
        constraint ck_agent_runs_visibility check (visibility in ('TEAM', 'PRIVATE')),
    private_member_id    bigint,
    -- 유형만 담은 정제 요약
    public_summary       text,
    -- 방 실행과 고충(비공개) 실행의 LangGraph 상태를 분리한다
    checkpoint_thread_id varchar(150) not null,
    ended_at             timestamptz,
    created_at           timestamptz  not null,
    updated_at           timestamptz  not null,
    -- 같은 사건으로 두 번 실행하지 않는다
    constraint uq_agent_runs_trigger unique (room_id, trigger_kind, trigger_key)
);

create table agent_steps (
    id                    bigint generated always as identity primary key,
    run_id                bigint       not null
        constraint fk_agent_steps_run references agent_runs (id),
    sequence              integer      not null,
    tool_name             varchar(100) not null,
    -- 짧은 행동 근거. 모델 내부 사고과정은 저장하지 않는다
    reason_summary        varchar(500) not null,
    public_input_summary  jsonb,
    public_output_summary jsonb,
    result_code           varchar(80)  not null,
    -- 쓰기 3회 한도를 세는 데 쓴다
    is_write              boolean      not null,
    created_at            timestamptz  not null,
    updated_at            timestamptz  not null,
    constraint uq_agent_steps_sequence unique (run_id, sequence)
);

create table messages (
    id                  bigint generated always as identity primary key,
    room_id             bigint      not null,
    visibility          varchar(20) not null
        constraint ck_messages_visibility check (visibility in ('TEAM', 'PRIVATE')),
    private_member_id   bigint,
    -- 에이전트가 보낸 메시지는 NULL
    sender_member_id    bigint,
    sender_kind         varchar(20) not null
        constraint ck_messages_sender_kind check (sender_kind in ('MEMBER', 'AGENT', 'SYSTEM')),
    kind                varchar(30) not null
        constraint ck_messages_kind
            check (kind in ('CHAT', 'FOLLOWUP', 'ASSIGNMENT', 'VOTE', 'APPROVAL_CARD', 'SUMMARY',
                            'PRIVATE_REPLY')),
    -- 평문. 출력할 때 이스케이프한다
    body                text        not null,
    reply_to_id         bigint
        constraint fk_messages_reply_to references messages (id),
    agent_run_id        bigint
        constraint fk_messages_agent_run references agent_runs (id),
    vote_id             bigint,
    assignment_offer_id bigint
        constraint fk_messages_assignment_offer references task_assignments (id),
    approval_id         bigint,
    -- 방 안의 정렬 순번. 빠진 번호가 있어도 된다
    sequence            bigint      not null,
    created_at          timestamptz not null,
    updated_at          timestamptz not null,
    constraint uq_messages_room_sequence unique (room_id, sequence),
    -- 1:1 메시지는 주인이 반드시 있고, 팀 메시지에는 주인이 없다
    constraint ck_messages_private_owner check ((visibility = 'PRIVATE') = (private_member_id is not null)),
    -- 승인 카드 ID는 1:1 메시지에만 붙인다(제보자 승인이 팀에 드러나면 안 된다)
    constraint ck_messages_approval_private check (approval_id is null or visibility = 'PRIVATE')
);

-- 대화 목록을 방·가시성·소유자로 거르고 순번으로 정렬한다
create index ix_messages_room_visibility on messages (room_id, visibility, private_member_id, sequence);

create table followups (
    id                  bigint generated always as identity primary key,
    room_id             bigint      not null,
    member_id           bigint      not null,
    -- 방 시간대 기준 날짜. 계산은 Spring이 한다
    local_date          date        not null,
    task_id             bigint      not null
        constraint fk_followups_task references tasks (id),
    question_message_id bigint      not null
        constraint fk_followups_question references messages (id),
    reply_message_id    bigint
        constraint fk_followups_reply references messages (id),
    reply_class         varchar(20)
        constraint ck_followups_reply_class
            check (reply_class in ('DONE', 'PROGRESS', 'BLOCKED', 'CANNOT')),
    responded_at        timestamptz,
    created_at          timestamptz not null,
    updated_at          timestamptz not null,
    -- 같은 방, 같은 사람에게 팔로업은 하루 1회(PRD)
    constraint uq_followups unique (room_id, member_id, local_date)
);
