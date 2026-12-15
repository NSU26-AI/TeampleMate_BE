CREATE TABLE jobs (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    owner_user_id bigint NOT NULL REFERENCES users(id),
    room_id bigint REFERENCES rooms(id),
    kind varchar(30) NOT NULL CHECK (kind IN ('TIMETABLE_PARSE', 'ASSIGNMENT_PARSE', 'PLAN', 'MEETING_PROCESS', 'REPORT_PDF')),
    resource_id bigint CHECK (resource_id > 0),
    status varchar(20) NOT NULL CHECK (status IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED')),
    stage varchar(30),
    attempt integer NOT NULL DEFAULT 0 CHECK (attempt >= 0),
    error_code varchar(80),
    started_at timestamptz,
    finished_at timestamptz,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CHECK ((kind = 'TIMETABLE_PARSE' AND room_id IS NULL) OR (kind <> 'TIMETABLE_PARSE' AND room_id IS NOT NULL))
);
CREATE INDEX jobs_status_created_idx ON jobs(status, created_at);
CREATE INDEX jobs_owner_idx ON jobs(owner_user_id);
