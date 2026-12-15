ALTER TABLE timetables ADD CONSTRAINT timetables_id_user_unique UNIQUE (id, user_id);

CREATE TABLE schedule_events (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES users(id),
    timetable_id bigint,
    kind varchar(20) NOT NULL CHECK (kind IN ('CLASS', 'WORK', 'CLUB', 'EXAM', 'ETC')),
    title varchar(200) NOT NULL CHECK (char_length(btrim(title)) BETWEEN 1 AND 200),
    location varchar(200),
    recurrence varchar(20) NOT NULL CHECK (recurrence IN ('WEEKLY', 'ONCE')),
    day_of_week smallint,
    start_time time,
    end_time time,
    starts_at timestamptz,
    ends_at timestamptz,
    valid_from date,
    valid_until date,
    timezone varchar(50) NOT NULL DEFAULT 'Asia/Seoul',
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    FOREIGN KEY (timetable_id, user_id) REFERENCES timetables(id, user_id),
    CHECK ((kind = 'CLASS' AND timetable_id IS NOT NULL) OR (kind <> 'CLASS' AND timetable_id IS NULL)),
    CHECK ((recurrence = 'WEEKLY' AND day_of_week BETWEEN 1 AND 7
                AND day_of_week IS NOT NULL AND start_time IS NOT NULL AND end_time IS NOT NULL
                AND start_time < end_time AND end_time < time '24:00:00'
                AND starts_at IS NULL AND ends_at IS NULL)
        OR (recurrence = 'ONCE' AND starts_at IS NOT NULL AND ends_at IS NOT NULL AND starts_at < ends_at
                AND day_of_week IS NULL AND start_time IS NULL AND end_time IS NULL
                AND valid_from IS NULL AND valid_until IS NULL)),
    CHECK ((valid_from IS NULL AND valid_until IS NULL)
        OR (valid_from IS NOT NULL AND valid_until IS NOT NULL AND valid_from <= valid_until))
);
CREATE INDEX schedule_events_user_kind_idx ON schedule_events(user_id, kind);
CREATE INDEX schedule_events_timetable_idx ON schedule_events(timetable_id, day_of_week, start_time, id);

INSERT INTO schedule_events(user_id, timetable_id, kind, title, location, recurrence,
    day_of_week, start_time, end_time, timezone, created_at, updated_at)
SELECT t.user_id, t.id, 'CLASS', e.value->>'title', e.value->>'location', 'WEEKLY',
    (e.value->>'dayOfWeek')::smallint, (e.value->>'startTime')::time, (e.value->>'endTime')::time,
    'Asia/Seoul', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
FROM timetables t
CROSS JOIN LATERAL jsonb_array_elements(COALESCE(t.parsed_result->'events', '[]'::jsonb)) WITH ORDINALITY e(value, position)
ORDER BY t.id, e.position;
