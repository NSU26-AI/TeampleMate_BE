/*
 * 기여 리포트 테이블(report_snapshots, report_confirmations)의 제약을 고정하는 통합 테스트(#68 Task 1, F-xx 기여 리포트).
 * 막으려는 문제: 서비스 코드에 빈틈이 있어도 같은 방에 같은 버전의 리포트가 두 개 생기는 것,
 * 한 팀원의 확인 행이 한 리포트에 두 개 생기는 것, 허용 밖 상태값이 저장되는 것,
 * 64자를 넘는 content_hash가 저장되는 것(ERD report_snapshots / report_confirmations).
 *
 * 제약 검사는 엔티티를 거치지 않고 SQL로 직접 넣는다. DB가 스스로 막는지 확인해야 하기 때문이다.
 * 엔티티를 거치지 않고 JdbcTemplate으로 마이그레이션이 만든 테이블과 제약을 직접 검증한다(테이블이 없으면 여기서 실패한다).
 * 방, 팀원 ID는 아무 숫자를 쓴다(task 테이블과 같은 방식). 테스트끼리 간섭하지 않게 방 ID는 매번 새로 뽑는다.
 */
package com.teamplemate.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teamplemate.PostgresTestConfig;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
@Import(PostgresTestConfig.class)
class ReportSchemaTest {

    /** 테스트마다 다른 방 ID를 주기 위한 카운터. DB는 테스트 사이에 비워지지 않는다. */
    private static final AtomicLong ROOM_SEQ = new AtomicLong(910_000L);
    private static final String HASH_64 = "a".repeat(64);

    private final JdbcTemplate jdbc;

    @Autowired
    ReportSchemaTest(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Test
    @DisplayName("같은 방의 같은 버전 리포트는 DB가 거절한다 (room_id + version UNIQUE)")
    void roomVersionIsUnique() {
        long roomId = ROOM_SEQ.incrementAndGet();
        insertSnapshot(roomId, 1, "AWAITING_CONFIRMATIONS", HASH_64);
        // 다른 버전, 다른 방의 같은 버전은 서로 다른 리포트다
        insertSnapshot(roomId, 2, "AWAITING_CONFIRMATIONS", HASH_64);
        insertSnapshot(ROOM_SEQ.incrementAndGet(), 1, "AWAITING_CONFIRMATIONS", HASH_64);

        assertThatThrownBy(() -> insertSnapshot(roomId, 1, "READY", HASH_64))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    @DisplayName("한 리포트에 같은 팀원의 확인 행은 하나만 (report_id + member_id UNIQUE)")
    void reportMemberIsUnique() {
        long reportId = insertSnapshot(ROOM_SEQ.incrementAndGet(), 1, "AWAITING_CONFIRMATIONS", HASH_64);
        insertConfirmation(reportId, 10L, HASH_64);
        // 같은 리포트의 다른 팀원은 허용된다
        insertConfirmation(reportId, 11L, HASH_64);

        assertThatThrownBy(() -> insertConfirmation(reportId, 10L, HASH_64))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    @DisplayName("리포트 status는 5개 값만 허용한다 (CHECK)")
    void statusIsChecked() {
        long roomId = ROOM_SEQ.incrementAndGet();
        int version = 1;
        // ERD에 있는 5개 값은 모두 저장된다
        for (String ok : new String[] {"AWAITING_CONFIRMATIONS", "READY", "GENERATING", "GENERATED", "SUPERSEDED"}) {
            insertSnapshot(roomId, version++, ok, HASH_64);
        }

        int next = version;
        assertThatThrownBy(() -> insertSnapshot(roomId, next, "PUBLISHED", HASH_64))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("check constraint");
    }

    @Test
    @DisplayName("리포트 content_hash는 64자를 넘으면 거절하고, 64자는 저장된다")
    void snapshotContentHashIsLimitedTo64() {
        long roomId = ROOM_SEQ.incrementAndGet();
        insertSnapshot(roomId, 1, "AWAITING_CONFIRMATIONS", HASH_64);

        assertThatThrownBy(() -> insertSnapshot(roomId, 2, "AWAITING_CONFIRMATIONS", "a".repeat(65)))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject(
                "select char_length(content_hash) from report_snapshots where room_id = ? and version = 1",
                Integer.class, roomId)).isEqualTo(64);
    }

    @Test
    @DisplayName("확인 행의 content_hash도 64자를 넘으면 거절한다")
    void confirmationContentHashIsLimitedTo64() {
        long reportId = insertSnapshot(ROOM_SEQ.incrementAndGet(), 1, "AWAITING_CONFIRMATIONS", HASH_64);

        assertThatThrownBy(() -> insertConfirmation(reportId, 10L, "b".repeat(65)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("없는 리포트를 가리키는 확인 행은 저장할 수 없다 (FK)")
    void confirmationRequiresSnapshot() {
        assertThatThrownBy(() -> insertConfirmation(Long.MAX_VALUE, 10L, HASH_64))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("foreign key constraint");
    }

    private long insertSnapshot(long roomId, int version, String status, String contentHash) {
        return jdbc.queryForObject("""
                insert into report_snapshots (room_id, version, snapshot, content_hash, status,
                                              required_member_ids, created_at, updated_at)
                values (?, ?, '{"subject":"캡스톤","members":[]}'::jsonb, ?, ?,
                        '[10,11]'::jsonb, '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z')
                returning id
                """, Long.class, roomId, version, contentHash, status);
    }

    private void insertConfirmation(long reportId, long memberId, String contentHash) {
        jdbc.update("""
                insert into report_confirmations (report_id, member_id, content_hash, created_at, updated_at)
                values (?, ?, ?, '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z')
                """, reportId, memberId, contentHash);
    }
}
