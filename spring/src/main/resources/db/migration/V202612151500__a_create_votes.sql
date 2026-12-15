-- 투표 엔진(ERD votes, vote_options, vote_eligible_members, ballots, 이슈 #88).
-- A 도메인 테이블이며 B가 착수했다(#72). 회의 시간·재배분·팀 규칙 투표가 함께 쓴다.
-- ERD의 MySQL 타입은 PostgreSQL 타입으로 바꿔 적었다. FK의 삭제 규칙은 기본값(삭제 거절)이다.

create table votes (
    id                bigint generated always as identity primary key,
    room_id           bigint       not null
        constraint fk_votes_room references rooms (id),
    kind              varchar(20)  not null
        constraint ck_votes_kind check (kind in ('MEETING_TIME', 'REASSIGN', 'TEAM_RULE')),
    -- meetings 테이블이 아직 없어 FK는 회의 작업에서 건다
    meeting_id        bigint,
    task_id           bigint
        constraint fk_votes_task references tasks (id),
    rule_proposal_id  bigint
        constraint fk_votes_rule_proposal references rule_proposals (id),
    title             varchar(300) not null,
    status            varchar(20)  not null
        constraint ck_votes_status check (status in ('OPEN', 'CLOSED', 'APPLIED', 'CANCELLED')),
    closes_at         timestamptz  not null,
    -- 최종 선택. 아래 vote_options를 만든 뒤 FK를 건다
    winning_option_id bigint,
    resolution        varchar(30)
        constraint ck_votes_resolution check (resolution in ('MAJORITY', 'TIE_OWNER', 'NO_VOTES_OWNER')),
    -- 낙관적 잠금. 중복 반영을 막는다
    version           integer      not null,
    created_at        timestamptz  not null,
    updated_at        timestamptz  not null,
    -- 종류마다 연결 대상이 하나씩 정해져 있다. 회의 투표의 meeting_id 필수 조건은 회의 작업에서 더한다
    constraint ck_votes_kind_link check (
        (kind = 'MEETING_TIME' and task_id is null and rule_proposal_id is null)
        or (kind = 'REASSIGN' and task_id is not null and rule_proposal_id is null and meeting_id is null)
        or (kind = 'TEAM_RULE' and rule_proposal_id is not null and task_id is null and meeting_id is null))
);

-- 마감 스케줄러가 끝낼 투표를 찾는다
create index ix_votes_status_closes on votes (status, closes_at);
-- 방의 투표 목록을 최신순으로 읽는다
create index ix_votes_room on votes (room_id, id desc);

create table vote_options (
    id         bigint generated always as identity primary key,
    vote_id    bigint       not null
        constraint fk_vote_options_vote references votes (id),
    label      varchar(300) not null,
    action     varchar(30)  not null
        constraint ck_vote_options_action
            check (action in ('SELECT_SLOT', 'POSTPONE', 'HANDOVER', 'REDUCE_SCOPE', 'ADOPT_RULE')),
    -- action별 실행 매개변수(newDueAt, targetMemberId 등)
    parameters jsonb        not null,
    position   integer      not null,
    created_at timestamptz  not null,
    updated_at timestamptz  not null,
    -- ballots와 votes가 "같은 투표의 선택지"를 복합 FK로 가리킬 수 있게 한다
    constraint uq_vote_options_vote unique (vote_id, id)
);

alter table votes add constraint fk_votes_winning_option
    foreign key (id, winning_option_id) references vote_options (vote_id, id);

create table vote_eligible_members (
    id         bigint generated always as identity primary key,
    vote_id    bigint      not null
        constraint fk_vote_eligible_vote references votes (id),
    member_id  bigint      not null
        constraint fk_vote_eligible_member references room_members (id),
    created_at timestamptz not null,
    updated_at timestamptz not null,
    constraint uq_vote_eligible unique (vote_id, member_id)
);

create table ballots (
    id         bigint generated always as identity primary key,
    vote_id    bigint      not null
        constraint fk_ballots_vote references votes (id),
    member_id  bigint      not null
        constraint fk_ballots_member references room_members (id),
    option_id  bigint      not null,
    cast_at    timestamptz not null,
    created_at timestamptz not null,
    updated_at timestamptz not null,
    constraint uq_ballots unique (vote_id, member_id),
    constraint fk_ballots_option foreign key (vote_id, option_id) references vote_options (vote_id, id)
);
