CREATE TABLE assignments (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    room_id bigint NOT NULL UNIQUE REFERENCES rooms(id),
    source_file_ids jsonb,
    source_text text,
    title varchar(200),
    goal text,
    state varchar(20) NOT NULL CHECK (state IN ('DRAFT', 'CONFIRMED')),
    parsed_result jsonb,
    confirmed_result jsonb,
    version integer NOT NULL CHECK (version >= 1),
    plan_state varchar(20) NOT NULL DEFAULT 'NOT_GENERATED' CHECK (plan_state IN ('NOT_GENERATED', 'DRAFT', 'CONFIRMED')),
    plan_version integer NOT NULL DEFAULT 1 CHECK (plan_version >= 1),
    readiness_result jsonb,
    confirmed_at timestamptz,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CHECK (source_file_ids IS NOT NULL OR source_text IS NOT NULL)
);

CREATE TABLE deliverables (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    assignment_id bigint NOT NULL REFERENCES assignments(id) ON DELETE CASCADE,
    title varchar(200) NOT NULL,
    description text,
    position integer NOT NULL CHECK (position >= 0),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL
);

CREATE TABLE rubric_items (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    assignment_id bigint NOT NULL REFERENCES assignments(id) ON DELETE CASCADE,
    title varchar(200) NOT NULL,
    points numeric(7,2) CHECK (points IS NULL OR points >= 0),
    criteria text,
    position integer NOT NULL CHECK (position >= 0),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL
);

CREATE TABLE milestones (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    room_id bigint NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
    assignment_id bigint REFERENCES assignments(id) ON DELETE CASCADE,
    title varchar(200) NOT NULL,
    starts_on date NOT NULL,
    due_on date NOT NULL,
    fixed_deadline boolean NOT NULL,
    position integer NOT NULL CHECK (position >= 0),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CHECK (due_on >= starts_on)
);
