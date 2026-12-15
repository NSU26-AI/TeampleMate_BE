CREATE TABLE timetables (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES users(id),
    source_file_id bigint REFERENCES files(id),
    version integer NOT NULL CHECK (version >= 1),
    state varchar(20) NOT NULL CHECK (state IN ('DRAFT', 'CONFIRMED', 'ARCHIVED')),
    parsed_result jsonb,
    confirmed_at timestamptz,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    UNIQUE (user_id, version)
);
