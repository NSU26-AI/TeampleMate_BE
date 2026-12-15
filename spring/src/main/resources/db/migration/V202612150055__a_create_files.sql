CREATE TABLE files (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    owner_user_id bigint NOT NULL REFERENCES users(id),
    room_id bigint REFERENCES rooms(id),
    kind varchar(30) NOT NULL CHECK (kind IN ('TIMETABLE', 'ASSIGNMENT', 'RUBRIC', 'RECORDING', 'REPORT')),
    storage_key varchar(500) NOT NULL UNIQUE,
    original_name varchar(255) NOT NULL CHECK (char_length(original_name) BETWEEN 1 AND 255),
    mime_type varchar(100) NOT NULL,
    size_bytes bigint NOT NULL CHECK (size_bytes >= 0),
    state varchar(20) NOT NULL CHECK (state IN ('UPLOADED', 'PROCESSING', 'READY', 'REJECTED')),
    retention_until timestamptz,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CHECK ((kind = 'TIMETABLE' AND room_id IS NULL) OR (kind <> 'TIMETABLE' AND room_id IS NOT NULL))
);
CREATE INDEX files_owner_kind_idx ON files(owner_user_id, kind);
CREATE INDEX files_room_kind_idx ON files(room_id, kind);
