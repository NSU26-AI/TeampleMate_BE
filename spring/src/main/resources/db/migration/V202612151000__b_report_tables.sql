-- B 도메인 report 컨텍스트의 테이블(ERD report_snapshots, report_confirmations, 이슈 #68).
--   report_snapshots     : 코드로 집계한 변경 불가 리포트 버전(재생성하면 version이 늘고 이전 것은 SUPERSEDED)
--   report_confirmations : 팀원별 본인 항목 확인과 설명 한 줄
--
-- 방·팀원·파일(A 도메인)을 가리키는 room_id, member_id, pdf_file_id는 FK 없이 bigint로 둔다(complaint 마이그레이션 선례).
-- report_confirmations.report_id만 같은 도메인이므로 FK를 건다(삭제 규칙 기본값: 삭제 거절).

create table report_snapshots (
    id                  bigint generated always as identity primary key,
    room_id             bigint      not null,
    -- 재생성할 때마다 1씩 늘어난다
    version             integer     not null,
    -- 과목명·팀명·기간·집계 근거 ID·멤버별 기록. 발언량, 점수, 순위, 고충 내용은 넣지 않는다(PRD)
    snapshot            jsonb       not null,
    -- 전원 확인이 같은 버전을 본 것인지 검증하는 SHA-256
    content_hash        char(64)    not null,
    status              varchar(30) not null
        constraint ck_report_snapshots_status
            check (status in ('AWAITING_CONFIRMATIONS', 'READY', 'GENERATING', 'GENERATED', 'SUPERSEDED')),
    -- 전원 확인된 버전의 PDF(files는 A 소유라 FK 없음)
    pdf_file_id         bigint,
    -- 확인 대상 팀원 ID 목록의 스냅샷
    required_member_ids jsonb       not null,
    created_at          timestamptz not null,
    updated_at          timestamptz not null,
    constraint uq_report_snapshots_room_version unique (room_id, version)
);

create table report_confirmations (
    id           bigint generated always as identity primary key,
    report_id    bigint      not null
        constraint fk_report_confirmations_report references report_snapshots (id),
    member_id    bigint      not null,
    -- 본인 설명(최대 500자)
    explanation  varchar(500),
    -- 확인하지 않았으면 NULL
    confirmed_at timestamptz,
    -- 확인 대상 집계본의 해시
    content_hash char(64)    not null,
    created_at   timestamptz not null,
    updated_at   timestamptz not null,
    constraint uq_report_confirmations_report_member unique (report_id, member_id)
);
