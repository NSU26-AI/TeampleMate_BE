-- B 도메인 task 컨텍스트의 테이블(ERD 3절, 설계 §4, 이슈 #26).
--   tasks              : 할 일 본체
--   task_assignments   : 담당 제안·수락·거절·이관 이력
--   task_steps         : 완료 체크리스트
--   task_events        : 기여 집계에 쓰는 업무 변경 기록(추가만 하고 고치지 않는다)
--   task_rubric_links  : 업무와 평가 항목의 연결
--
-- A 도메인 테이블(rooms, room_members, meetings, milestones, rubric_items)과 agent_runs를 가리키는 컬럼은
-- FK 없이 bigint로 둔다. 그 테이블들은 A 담당이거나 아직 없기 때문이다(설계 §4).
-- ERD는 MySQL 타입이라 PostgreSQL 타입으로 바꿔 적었다. FK의 삭제 규칙은 기본값(삭제 거절)이다.

create table tasks (
    id                    bigint generated always as identity primary key,
    room_id               bigint       not null,
    meeting_id            bigint,
    milestone_id          bigint,
    title                 varchar(200) not null,
    description           text,
    -- 필요한 skill_key 문자열 배열
    required_skills       jsonb        not null,
    estimated_minutes     integer      not null,
    due_at                timestamptz  not null,
    -- "지연"은 저장하지 않고 조회할 때 계산한다(TaskProgressPolicy.isOverdue)
    status                varchar(20)  not null
        constraint ck_tasks_status check (status in ('TODO', 'IN_PROGRESS', 'DONE', 'CANCELLED')),
    -- 수락한 담당 제안만 가리킨다. FK는 task_assignments를 만든 뒤 아래에서 건다
    current_assignment_id bigint,
    source                varchar(20)  not null
        constraint ck_tasks_source check (source in ('PLAN', 'MEETING', 'MANUAL')),
    -- 계획 초안에서 나온 업무는 확정 전까지 false
    is_active             boolean      not null,
    -- 낙관적 잠금. 다른 곳에서 먼저 고쳤으면 409 VERSION_CONFLICT
    version               integer      not null,
    -- ERD에 없는 컬럼: 회의록 확정의 멱등 처리(ERD 4절 "작업 ID + 추출 후보 키")를 저장한다
    origin_job_id         bigint,
    origin_candidate_key  varchar(100),
    created_at            timestamptz  not null,
    updated_at            timestamptz  not null,
    -- NULL끼리는 서로 다른 값으로 보므로, 작업에서 나오지 않은 업무(둘 다 NULL)는 몇 개든 만들 수 있다
    constraint uq_tasks_origin unique (origin_job_id, origin_candidate_key),
    -- 한쪽만 NULL이면 위 UNIQUE가 중복을 막지 못하므로 둘 다 있거나 둘 다 없게 한다
    constraint ck_tasks_origin_pair check ((origin_job_id is null) = (origin_candidate_key is null))
);

-- 방의 할 일 목록을 상태·마감으로 거른다
create index ix_tasks_room_status_due on tasks (room_id, status, due_at);

create table task_assignments (
    id              bigint generated always as identity primary key,
    task_id         bigint      not null
        constraint fk_task_assignments_task references tasks (id),
    member_id       bigint      not null,
    status          varchar(20) not null
        constraint ck_task_assignments_status
            check (status in ('PROPOSED', 'ACCEPTED', 'REJECTED', 'SUPERSEDED')),
    reason          text        not null,
    -- 코드가 계산한 점수와 근거(ScoreSnapshot)
    score_snapshot  jsonb       not null,
    volunteered     boolean     not null,
    proposed_at     timestamptz not null,
    responded_at    timestamptz,
    ended_at        timestamptz,
    -- ERD에 없는 컬럼: 거절 사유(OfferResponse.reason)를 저장한다
    response_reason text,
    created_at      timestamptz not null,
    updated_at      timestamptz not null
);

create index ix_task_assignments_task_status on task_assignments (task_id, status);

-- 부분 유니크 인덱스: WHERE에 맞는 행끼리만 중복을 막는다.
-- 서비스 검증에 빈틈이 있거나 요청이 동시에 와도 업무당 열린 제안 1개, 수락 담당 1개를 DB가 지킨다.
create unique index uq_task_assignments_open on task_assignments (task_id) where status = 'PROPOSED';
create unique index uq_task_assignments_accepted on task_assignments (task_id) where status = 'ACCEPTED';

-- tasks와 task_assignments가 서로를 가리키므로 두 테이블을 만든 뒤에 건다
alter table tasks
    add constraint fk_tasks_current_assignment
        foreign key (current_assignment_id) references task_assignments (id);

create table task_steps (
    id                     bigint generated always as identity primary key,
    task_id                bigint       not null
        constraint fk_task_steps_task references tasks (id),
    text                   varchar(500) not null,
    position               integer      not null,
    -- 체크하지 않은 단계는 두 컬럼 모두 NULL
    completed_at           timestamptz,
    completed_by_member_id bigint,
    created_at             timestamptz  not null,
    updated_at             timestamptz  not null
);

create index ix_task_steps_task on task_steps (task_id, position);

create table task_events (
    id              bigint generated always as identity primary key,
    task_id         bigint      not null
        constraint fk_task_events_task references tasks (id),
    -- 시스템이 바꾼 것이면 NULL
    actor_member_id bigint,
    agent_run_id    bigint,
    -- EDITED는 ERD에 없지만 내용 수정 이력을 남기려고 추가했다(사용자 승인)
    kind            varchar(40) not null
        constraint ck_task_events_kind
            check (kind in ('CREATED', 'ASSIGNED', 'STEP_CHECKED', 'STEP_UNCHECKED', 'COMPLETED',
                            'REOPENED', 'DUE_CHANGED', 'HANDED_OVER', 'SCOPE_REDUCED', 'EDITED')),
    -- 변경 전후, 당시 담당자·마감·근거. 고충 원문은 넣지 않는다
    payload         jsonb       not null,
    occurred_at     timestamptz not null,
    created_at      timestamptz not null,
    updated_at      timestamptz not null
);

create index ix_task_events_task_occurred on task_events (task_id, occurred_at);

create table task_rubric_links (
    id             bigint generated always as identity primary key,
    task_id        bigint      not null
        constraint fk_task_rubric_links_task references tasks (id),
    rubric_item_id bigint      not null,
    created_at     timestamptz not null,
    updated_at     timestamptz not null,
    constraint uq_task_rubric_links unique (task_id, rubric_item_id)
);
