-- 회의 시간 후보 스냅샷. 투표와 확정 때 원본 회의와 만료 시각을 다시 확인한다.
create table meeting_candidates (
    id bigint generated always as identity primary key,
    meeting_id bigint not null constraint fk_meeting_candidates_meeting references meetings (id),
    starts_at timestamptz not null,
    ends_at timestamptz not null,
    relaxation varchar(20) not null constraint ck_meeting_candidates_relaxation
        check (relaxation in ('NONE', 'LATE_JOIN', 'SHORTEN')),
    late_member_id bigint constraint fk_meeting_candidates_member references room_members (id),
    late_join_at timestamptz,
    calculation_version varchar(30) not null,
    expires_at timestamptz not null,
    created_at timestamptz not null,
    updated_at timestamptz not null,
    constraint ck_meeting_candidates_interval check (starts_at < ends_at),
    constraint ck_meeting_candidates_late check (
        (relaxation = 'LATE_JOIN' and late_member_id is not null and late_join_at is not null
            and starts_at < late_join_at and late_join_at < ends_at)
        or (relaxation <> 'LATE_JOIN' and late_member_id is null and late_join_at is null))
);
create index ix_meeting_candidates_meeting on meeting_candidates (meeting_id, created_at desc, id desc);
