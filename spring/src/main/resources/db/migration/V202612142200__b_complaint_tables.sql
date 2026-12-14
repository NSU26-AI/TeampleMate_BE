-- B 도메인 complaint 컨텍스트의 테이블(ERD 3절, 이슈 #30).
--   complaints         : 제보자 전용 고충 접수와 처리 상태
--   rule_proposals     : 규칙 제안 초안과 버전
--   proposal_reviews   : 검토 에이전트의 검토 결과
--   proposal_approvals : 제보자의 게시 동의
--
-- 방·팀원·투표(A 도메인)를 가리키는 컬럼은 FK 없이 bigint로 둔다. FK의 삭제 규칙은 기본값(삭제 거절)이다.
-- ERD와 다른 점: complaints.category는 NULL 허용(접수 때는 분류 전), rule_proposals.agent_run_id 추가(계획 Task 1).
-- 이 파일은 이슈 #30의 마이그레이션을 하나로 합친 것이다: 위 4개 테이블, messages 순번 인덱스 분리,
-- rule_proposals의 closed_at·drafted_at·passed_at 컬럼. 아직 배포되지 않아 합쳤다.

create table complaints (
    id                    bigint generated always as identity primary key,
    room_id               bigint      not null,
    -- 제보자. 팀에게는 절대 노출하지 않는다
    reporter_member_id    bigint      not null,
    -- 원문은 이 PRIVATE 메시지에만 있다
    source_message_id     bigint      not null
        constraint fk_complaints_source_message references messages (id),
    category              varchar(30)
        constraint ck_complaints_category
            check (category in ('ATTENDANCE', 'DELAY', 'WORKLOAD', 'NO_RESPONSE', 'UNVERIFIABLE')),
    -- 에이전트에게 주는 최소 요약. 원문을 넣지 않는다
    summary               text,
    status                varchar(30) not null
        constraint ck_complaints_status
            check (status in ('RECEIVED', 'VERIFIED', 'UNVERIFIED', 'REVIEWING', 'AWAITING_APPROVAL',
                              'APPROVED', 'REJECTED', 'EXPIRED', 'PUBLISHED', 'RESOLVED')),
    -- 확인한 기록과 계산 값. 원문을 넣지 않는다
    verification_snapshot jsonb,
    -- FK는 rule_proposals를 만든 뒤에 건다(두 테이블이 서로를 가리킨다)
    rule_proposal_id      bigint
        constraint uq_complaints_rule_proposal unique,
    next_check_at         timestamptz,
    created_at            timestamptz not null,
    updated_at            timestamptz not null
);

-- 미확인 고충의 재확인 대상을 찾는다
create index ix_complaints_status_next_check on complaints (status, next_check_at);

create table rule_proposals (
    id                bigint generated always as identity primary key,
    room_id           bigint      not null,
    -- 팀 공개 응답에는 넣지 않는다
    source            varchar(20) not null
        constraint ck_rule_proposals_source check (source in ('COMPLAINT', 'DATA_PATTERN')),
    -- 고충 하나에서 제안은 하나. 데이터 패턴 제안은 NULL
    complaint_id      bigint
        constraint fk_rule_proposals_complaint references complaints (id)
        constraint uq_rule_proposals_complaint unique,
    -- 초안을 쓴 에이전트 실행
    agent_run_id      bigint      not null
        constraint fk_rule_proposals_agent_run references agent_runs (id),
    -- 문구·선택지·근거가 바뀌면 늘어난다(낙관적 락이 아니라 업무 버전)
    version           integer     not null,
    text              text        not null,
    options           jsonb       not null,
    -- 검토와 승인이 어떤 내용을 본 것인지 고정하는 SHA-256
    content_hash      char(64)    not null,
    status            varchar(30) not null
        constraint ck_rule_proposals_status
            check (status in ('DRAFT', 'REVIEW_FAILED', 'REVIEW_PASSED', 'AWAITING_APPROVAL', 'APPROVED',
                              'REJECTED', 'EXPIRED', 'PUBLISHED', 'HELD')),
    evidence_snapshot jsonb       not null,
    -- 투표(A 도메인) ID. 한 투표는 한 제안에만 연결된다
    published_vote_id bigint
        constraint uq_rule_proposals_published_vote unique,
    created_at        timestamptz not null,
    updated_at        timestamptz not null
);

alter table complaints
    add constraint fk_complaints_rule_proposal foreign key (rule_proposal_id) references rule_proposals (id);

create table proposal_reviews (
    id               bigint generated always as identity primary key,
    proposal_id      bigint       not null
        constraint fk_proposal_reviews_proposal references rule_proposals (id),
    proposal_version integer      not null,
    content_hash     char(64)     not null,
    -- 최초 검토 0, 재작성 뒤 1, 2
    attempt          integer      not null,
    passed           boolean      not null,
    failure_reasons  jsonb        not null,
    review_run_key   varchar(100) not null
        constraint uq_proposal_reviews_run_key unique,
    created_at       timestamptz  not null,
    updated_at       timestamptz  not null,
    constraint uq_proposal_reviews_attempt unique (proposal_id, proposal_version, attempt)
);

create table proposal_approvals (
    id                 bigint generated always as identity primary key,
    proposal_id        bigint      not null
        constraint fk_proposal_approvals_proposal references rule_proposals (id),
    proposal_version   integer     not null,
    content_hash       char(64)    not null,
    reporter_member_id bigint      not null,
    status             varchar(20) not null
        constraint ck_proposal_approvals_status
            check (status in ('PENDING', 'APPROVED', 'REJECTED', 'EXPIRED')),
    -- 요청 후 24시간
    expires_at         timestamptz not null,
    responded_at       timestamptz,
    created_at         timestamptz not null,
    updated_at         timestamptz not null,
    constraint uq_proposal_approvals_version unique (proposal_id, proposal_version)
);

-- 승인 테이블이 생겼으므로 메시지의 승인 카드 ID에 FK를 건다
alter table messages
    add constraint fk_messages_approval foreign key (approval_id) references proposal_approvals (id);

-- 비공개 실행에는 소유자가 있고, 팀 실행에는 없다(AgentRun.queue의 규칙을 DB도 지킨다)
alter table agent_runs
    add constraint ck_agent_runs_private_owner check ((visibility = 'PRIVATE') = (private_member_id is not null));

-- 메시지 순번을 팀과 1:1로 나눈다(이슈 #30).
-- 1:1 메시지가 팀 순번을 같이 쓰면 팀 대화(A070)의 sequence에 빈 번호가 생겨 고충이 접수된 때를 짐작할 수 있다.
--   TEAM    : 방 안에서 순번이 유일하다.
--   PRIVATE : (방, 주인)마다 자기 순번을 센다. 서로 다른 사람의 1:1은 같은 번호를 써도 된다.
-- PostgreSQL은 UNIQUE에서 NULL을 서로 다른 값으로 보므로 private_member_id가 NULL인 팀 메시지까지 한 제약으로
-- 묶을 수 없어, 가시성별 부분 유니크 인덱스 2개로 나눈다.
alter table messages drop constraint uq_messages_room_sequence;
create unique index uq_messages_team_sequence on messages (room_id, sequence) where visibility = 'TEAM';
create unique index uq_messages_private_sequence
    on messages (room_id, private_member_id, sequence) where visibility = 'PRIVATE';

-- ============================================================================
-- rule_proposals 보조 시각 컬럼 3개(closed_at, drafted_at, passed_at)
-- ============================================================================

-- 규칙 제안이 끝난(PUBLISHED, HELD) 방 시각. ERD에 없는 컬럼이다(이슈 #30).
-- 데이터 패턴 제안을 끝난 지 14일 안에 다시 올리지 않으려면 그 시각이 필요하다.
-- updated_at은 서버 시계라 데모 시간 이동(F-17)을 따르지 않아 따로 둔다.
alter table rule_proposals add column closed_at timestamptz;

-- 지금 버전의 초안을 쓴 방 시각(이슈 #30). ERD에 없는 컬럼이다.
-- 게시되지 못하고 멈춘 데이터 패턴 초안을 시간이 지나면 무시하려면 필요하다.
-- created_at은 서버 시계라 데모 시간 이동(F-17)을 따르지 않는다.
-- NULL이면 created_at으로 본다(이 컬럼 전에 저장한 행).
alter table rule_proposals add column drafted_at timestamptz;

-- 검토를 통과한 방 시각. 데이터 패턴 제안은 동의할 제보자가 없어 이 시각이 게시 배치의 기준이다(A104).
-- proposal_reviews.created_at은 서버 시계라 데모 시간 이동(F-17)이 반영되지 않아 따로 둔다.
alter table rule_proposals add column passed_at timestamptz;
