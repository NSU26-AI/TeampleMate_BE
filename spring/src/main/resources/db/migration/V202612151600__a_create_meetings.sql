-- 회의·회의록 테이블(ERD meetings, meeting_agenda_items, meeting_participants, meeting_minutes,
-- meeting_speakers, utterances, decisions, 이슈 #91). A 도메인 테이블이며 B가 착수했다.
-- meeting_candidates(후보 조율, A037)는 팀원 범위라 만들지 않는다.
-- ERD의 MySQL 타입은 PostgreSQL 타입으로 바꿔 적었다. FK의 삭제 규칙은 기본값(삭제 거절)이다.

create table meetings (
    id                bigint generated always as identity primary key,
    room_id           bigint      not null
        constraint fk_meetings_room references rooms (id),
    status            varchar(30) not null
        constraint ck_meetings_status check (status in
            ('DRAFT', 'VOTING', 'SCHEDULED', 'PROCESSING', 'COMPLETED', 'CANCELLED')),
    -- 확정 전에는 비어 있다
    starts_at         timestamptz,
    ends_at           timestamptz,
    location          varchar(200),
    recording_file_id bigint
        constraint fk_meetings_recording_file references files (id),
    processed_at      timestamptz,
    -- 낙관적 잠금. 동시 수정 충돌을 막는다
    version           integer     not null,
    created_at        timestamptz not null,
    updated_at        timestamptz not null
);

-- 방의 회의를 시작 시각순으로 읽는다
create index ix_meetings_room_starts on meetings (room_id, starts_at);

create table meeting_agenda_items (
    id          bigint generated always as identity primary key,
    meeting_id  bigint      not null
        constraint fk_agenda_meeting references meetings (id),
    text        text        not null,
    source_kind varchar(30) not null
        constraint ck_agenda_source_kind check (source_kind in
            ('MANUAL', 'DEFERRED_DECISION', 'BLOCKED_TASK', 'MILESTONE', 'DEVIL_CARD', 'UNASSIGNED_TASKS')),
    -- 종류별 원천 ID. 존재 여부는 서비스가 검증한다
    source_id   bigint,
    position    integer     not null,
    created_at  timestamptz not null,
    updated_at  timestamptz not null
);

create index ix_agenda_meeting on meeting_agenda_items (meeting_id, position);

create table meeting_participants (
    id                   bigint generated always as identity primary key,
    meeting_id           bigint      not null
        constraint fk_participants_meeting references meetings (id),
    member_id            bigint      not null
        constraint fk_participants_member references room_members (id),
    -- 본인이 녹음에 동의한 시각
    recording_consent_at timestamptz,
    -- 본인이 참석 체크한 서버 시각
    arrived_at           timestamptz,
    -- 출석을 보정할 때의 사유
    correction_reason    varchar(500),
    created_at           timestamptz not null,
    updated_at           timestamptz not null,
    constraint uq_participants unique (meeting_id, member_id)
);

create table meeting_minutes (
    id                     bigint generated always as identity primary key,
    -- 회의마다 회의록은 하나다
    meeting_id             bigint      not null
        constraint uq_minutes_meeting unique
        constraint fk_minutes_meeting references meetings (id),
    summary                text        not null,
    -- 확정 전 업무 후보(키, 기존 업무 연결, 자원자, 설명)
    task_candidates        jsonb       not null,
    state                  varchar(20) not null
        constraint ck_minutes_state check (state in ('DRAFT', 'CONFIRMED')),
    -- 수정 버전. 낙관적 잠금에 쓴다
    version                integer     not null,
    confirmed_by_member_id bigint
        constraint fk_minutes_confirmer references room_members (id),
    confirmed_at           timestamptz,
    created_at             timestamptz not null,
    updated_at             timestamptz not null,
    -- 확정됐으면 확정자와 시각이 함께 있고, 아니면 둘 다 없다
    constraint ck_minutes_confirm check (
        (state = 'CONFIRMED' and confirmed_by_member_id is not null and confirmed_at is not null)
        or (state = 'DRAFT' and confirmed_by_member_id is null and confirmed_at is null))
);

create table meeting_speakers (
    id             bigint generated always as identity primary key,
    meeting_id     bigint      not null
        constraint fk_speakers_meeting references meetings (id),
    -- 화자 분리 결과의 구분 코드
    speaker_key    varchar(50) not null,
    -- 누구인지 모르면 비어 있다
    member_id      bigint
        constraint fk_speakers_member references room_members (id),
    mapping_source varchar(20) not null
        constraint ck_speakers_source check (mapping_source in ('UNMAPPED', 'AI_GUESS', 'MANUAL')),
    created_at     timestamptz not null,
    updated_at     timestamptz not null,
    constraint uq_speakers unique (meeting_id, speaker_key)
);

create table utterances (
    id         bigint generated always as identity primary key,
    meeting_id bigint      not null
        constraint fk_utterances_meeting references meetings (id),
    speaker_id bigint      not null
        constraint fk_utterances_speaker references meeting_speakers (id),
    -- 녹음 기준 시작·끝(밀리초)
    start_ms   integer     not null,
    end_ms     integer     not null,
    text       text        not null,
    sequence   integer     not null,
    created_at timestamptz not null,
    updated_at timestamptz not null,
    constraint uq_utterances unique (meeting_id, sequence)
);

create table decisions (
    id                  bigint generated always as identity primary key,
    meeting_id          bigint      not null
        constraint fk_decisions_meeting references meetings (id),
    text                text        not null,
    status              varchar(20) not null
        constraint ck_decisions_status check (status in ('DECIDED', 'DEFERRED')),
    -- 지난 결정과 충돌할 때 그 결정
    conflicts_with_id   bigint
        constraint fk_decisions_conflict references decisions (id),
    -- 근거 발언 ID 목록. 같은 회의의 발언인지는 서비스가 검증한다
    source_utterance_ids jsonb     not null,
    -- 회의록이 확정되었는가
    confirmed           boolean     not null,
    created_at          timestamptz not null,
    updated_at          timestamptz not null
);

create index ix_decisions_meeting on decisions (meeting_id);

-- 투표(V202612151500)의 meeting_id에 FK를 건다. 그때는 meetings가 없었다
alter table votes add constraint fk_votes_meeting
    foreign key (meeting_id) references meetings (id);

-- 회의 시간 투표는 meeting_id가 필수다. 기존 ck_votes_kind_link의 다른 종류 조건은 그대로 둔다
alter table votes drop constraint ck_votes_kind_link;
alter table votes add constraint ck_votes_kind_link check (
    (kind = 'MEETING_TIME' and meeting_id is not null and task_id is null and rule_proposal_id is null)
    or (kind = 'REASSIGN' and task_id is not null and rule_proposal_id is null and meeting_id is null)
    or (kind = 'TEAM_RULE' and rule_proposal_id is not null and task_id is null and meeting_id is null));
