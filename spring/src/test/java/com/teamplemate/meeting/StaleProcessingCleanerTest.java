/*
 * 멈춘 녹음 정리 회의 복구 검증(I-2). 막으려는 잘못:
 *  - 서버 재시작 등으로 PROCESSING에 영구히 남아 다시 정리도 수동 입력도 못 하는 회의
 *  - 방금 시작해 정상적으로 도는 정리까지 되돌려 파이프라인의 저장과 충돌하는 것
 */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.meeting.service.MeetingCreationService;
import com.teamplemate.meeting.service.StaleProcessingCleaner;
import com.teamplemate.vote.VoteRows;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = "teamplemate.meeting.stale-cron=-")
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class StaleProcessingCleanerTest {

    private static final Instant STARTS = Instant.parse("2026-12-16T01:00:00Z");
    private static final Instant ENDS = Instant.parse("2026-12-16T02:00:00Z");

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private MeetingCreationService creation;
    @Autowired
    private StaleProcessingCleaner cleaner;

    @Test
    @DisplayName("30분 넘게 PROCESSING인 회의는 SCHEDULED로 돌아가고, 방금 시작한 회의와 다른 상태의 회의는 그대로다")
    void revertsOnlyStaleProcessing() {
        VoteRows.clear(jdbc);
        long roomId = VoteRows.room(jdbc);
        long owner = VoteRows.owner(jdbc, roomId);
        long stale = creation.createScheduled(roomId, STARTS, ENDS, List.of(owner));
        long fresh = creation.createScheduled(roomId, STARTS, ENDS, List.of(owner));
        long oldCompleted = creation.createScheduled(roomId, STARTS, ENDS, List.of(owner));
        Instant now = Instant.now();
        set(stale, "PROCESSING", now.minus(31, ChronoUnit.MINUTES));
        set(fresh, "PROCESSING", now.minus(2, ChronoUnit.MINUTES));
        set(oldCompleted, "COMPLETED", now.minus(5, ChronoUnit.HOURS));

        int recovered = cleaner.recoverStale();

        assertThat(recovered).isEqualTo(1);
        assertThat(status(stale)).isEqualTo("SCHEDULED");
        assertThat(status(fresh)).isEqualTo("PROCESSING");
        assertThat(status(oldCompleted)).isEqualTo("COMPLETED");
    }

    private void set(long meetingId, String status, Instant updatedAt) {
        jdbc.update("update meetings set status = ?, updated_at = ? where id = ?", status,
                java.sql.Timestamp.from(updatedAt), meetingId);
    }

    private String status(long meetingId) {
        return jdbc.queryForObject("select status from meetings where id = ?", String.class, meetingId);
    }
}
