CREATE TABLE rooms (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name varchar(100) NOT NULL CHECK (char_length(name) BETWEEN 1 AND 100),
    owner_member_id bigint,
    phase varchar(30) NOT NULL CHECK (phase IN ('PLANNING', 'SCHEDULING', 'MEETING_SCHEDULED',
        'PROCESSING', 'IN_PROGRESS', 'REVIEW', 'WRAP_UP', 'CLOSED')),
    deadline_at timestamptz NOT NULL,
    timezone varchar(50) NOT NULL DEFAULT 'Asia/Seoul',
    complaint_batch_time time NOT NULL DEFAULT '21:00',
    is_demo boolean NOT NULL DEFAULT false,
    demo_clock_at timestamptz,
    version integer NOT NULL CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CHECK (is_demo OR demo_clock_at IS NULL)
);
CREATE INDEX rooms_phase_deadline_idx ON rooms(phase, deadline_at);

CREATE TABLE room_members (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    room_id bigint NOT NULL REFERENCES rooms(id),
    user_id bigint NOT NULL REFERENCES users(id),
    nickname varchar(10) NOT NULL CHECK (char_length(nickname) BETWEEN 2 AND 10),
    role varchar(20) NOT NULL CHECK (role IN ('OWNER', 'MEMBER')),
    status varchar(20) NOT NULL CHECK (status IN ('ACTIVE', 'LEFT')),
    schedule_consent_at timestamptz NOT NULL,
    contribution_notice_at timestamptz NOT NULL,
    joined_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    UNIQUE(room_id, user_id),
    UNIQUE(room_id, nickname),
    UNIQUE(room_id, id)
);
CREATE INDEX room_members_room_status_idx ON room_members(room_id, status);
CREATE UNIQUE INDEX room_members_active_owner_idx ON room_members(room_id)
    WHERE role = 'OWNER' AND status = 'ACTIVE';

ALTER TABLE rooms ADD CONSTRAINT rooms_owner_same_room_fk
    FOREIGN KEY (id, owner_member_id) REFERENCES room_members(room_id, id)
    DEFERRABLE INITIALLY DEFERRED;

-- 순환 FK 초기화 중에만 NULL을 허용하고 커밋 시에는 같은 방의 활성 OWNER를 필수로 둔다.
CREATE FUNCTION check_room_owner() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    target_room_id bigint;
BEGIN
    IF TG_TABLE_NAME = 'rooms' THEN
        target_room_id := NEW.id;
    ELSIF TG_OP = 'DELETE' THEN
        target_room_id := OLD.room_id;
    ELSE
        target_room_id := NEW.room_id;
    END IF;
    IF EXISTS (
        SELECT 1 FROM rooms r
        LEFT JOIN room_members m ON m.room_id = r.id AND m.id = r.owner_member_id
        WHERE r.id = target_room_id AND (m.id IS NULL OR m.role <> 'OWNER' OR m.status <> 'ACTIVE')
    ) THEN
        RAISE EXCEPTION 'room requires an active owner' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER rooms_owner_required
    AFTER INSERT OR UPDATE ON rooms DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_room_owner();
CREATE CONSTRAINT TRIGGER room_members_owner_required
    AFTER UPDATE OR DELETE ON room_members DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_room_owner();
