CREATE TABLE idempotency_records (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    scope varchar(200) NOT NULL,
    request_key varchar(100) NOT NULL,
    request_hash char(64) NOT NULL,
    status varchar(20) NOT NULL CHECK (status IN ('IN_PROGRESS', 'COMPLETED')),
    response_code integer,
    response_body jsonb,
    expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    UNIQUE (scope, request_key),
    CHECK (char_length(scope) BETWEEN 1 AND 200),
    CHECK (char_length(request_key) BETWEEN 1 AND 100),
    CHECK (expires_at > created_at),
    CHECK ((status = 'IN_PROGRESS' AND response_code IS NULL AND response_body IS NULL)
        OR (status = 'COMPLETED' AND response_code IS NOT NULL
            AND response_code BETWEEN 200 AND 299 AND response_body IS NOT NULL))
);

CREATE INDEX idempotency_records_expires_at_idx ON idempotency_records(expires_at);
