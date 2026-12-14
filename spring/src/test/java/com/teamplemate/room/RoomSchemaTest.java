package com.teamplemate.room;

import static org.assertj.core.api.Assertions.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.user.service.UserService;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@Import(PostgresTestConfig.class)
class RoomSchemaTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired RoomCreationService creation;
    @Autowired UserService users;
    @Autowired PlatformTransactionManager manager;

    @Test
    void roomWithoutOwnerCannotCommit() {
        int before = jdbc.queryForObject("SELECT count(*) FROM rooms", Integer.class);
        assertThatThrownBy(() -> new TransactionTemplate(manager).executeWithoutResult(tx -> jdbc.update("""
                INSERT INTO rooms(name, phase, deadline_at, timezone, complaint_batch_time, is_demo,
                    version, created_at, updated_at)
                VALUES ('orphan', 'PLANNING', now() + interval '1 day', 'Asia/Seoul', '21:00', false, 1, now(), now())
                """))).isInstanceOf(RuntimeException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM rooms", Integer.class)).isEqualTo(before);
    }

    @Test
    void ownerMustBelongToSameRoom() {
        long first = createRoom();
        long second = createRoom();
        long original = owner(first);
        long other = owner(second);
        assertThatThrownBy(() -> new TransactionTemplate(manager).executeWithoutResult(tx ->
                jdbc.update("UPDATE rooms SET owner_member_id = ? WHERE id = ?", other, first)))
                .isInstanceOf(RuntimeException.class);
        assertThat(owner(first)).isEqualTo(original);
    }

    @Test
    void ownerCannotBecomeInactiveOrOrdinaryMemberWithoutReplacement() {
        long roomId = createRoom();
        long owner = owner(roomId);
        assertThatThrownBy(() -> jdbc.update("UPDATE room_members SET status = 'LEFT' WHERE id = ?", owner))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE room_members SET role = 'MEMBER' WHERE id = ?", owner))
                .isInstanceOf(RuntimeException.class);
        assertThat(jdbc.queryForObject("SELECT status || ':' || role FROM room_members WHERE id = ?", String.class, owner))
                .isEqualTo("ACTIVE:OWNER");
    }

    private long createRoom() {
        long user = users.signIn("room-schema-" + UUID.randomUUID(), "테스트");
        var input = new RoomInput("제약 확인", OffsetDateTime.parse("2027-01-01T00:00:00Z"),
                "Asia/Seoul", "방장별명", true, true);
        return Long.parseLong(creation.create(user, UUID.randomUUID().toString(), input).body().id());
    }

    private long owner(long roomId) {
        return jdbc.queryForObject("SELECT owner_member_id FROM rooms WHERE id = ?", Long.class, roomId);
    }
}
