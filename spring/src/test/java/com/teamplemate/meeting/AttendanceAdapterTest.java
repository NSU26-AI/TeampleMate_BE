/*
 * 출석 포트 어댑터(complaint AttendancePort, report MeetingAttendancePort 구현)의 판정을 고정한다(이슈 #91 Task 6).
 *
 * 기준: task-6-7-brief, PRD "지각 고충" 근거 규칙, ParticipantService의 지각 판정(시작+5분 정각은 지각 아님).
 * 막으려는 잘못: 미체크를 지각이나 결석으로 세는 것, 5분 경계 오판, 다른 방·기간 밖·취소 회의가 섞이는 것.
 * 어댑터는 BFakePortConfig의 @Primary Fake와 별개로 구체 클래스로 주입받아 실제 구현을 검증한다.
 */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.meeting.port.AttendanceAdapter;
import com.teamplemate.report.port.AttendanceFact;
import com.teamplemate.vote.VoteRows;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class AttendanceAdapterTest {

    private static final Instant STARTS = Instant.parse("2026-12-10T01:00:00Z");
    private static final Instant ENDS = Instant.parse("2026-12-10T02:00:00Z");

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private AttendanceAdapter adapter;

    private long room;
    private long a;
    private long b;

    @BeforeEach
    void seed() {
        VoteRows.clear(jdbc);
        room = VoteRows.room(jdbc);
        a = VoteRows.member(jdbc, room, "가영", "ACTIVE");
        b = VoteRows.member(jdbc, room, "나영", "ACTIVE");
    }

    @Test
    @DisplayName("체크한 참석은 arrived=true, 미체크는 arrived=false이고 둘 다 참석 예정자 수만큼 나온다")
    void arrivedAndUnchecked() {
        long m = meeting(room, "COMPLETED", STARTS, ENDS);
        participant(m, a, STARTS.minusSeconds(60));
        participant(m, b, null);

        List<AttendanceFact> facts = adapter.attendance(room, STARTS, ENDS.plusSeconds(1));

        assertThat(facts).containsExactlyInAnyOrder(new AttendanceFact(m, a, true), new AttendanceFact(m, b, false));
    }

    @Test
    @DisplayName("지각은 시작+5분을 넘어야 한다: 정확히 5분은 아니고 5분 1초는 지각, 미체크는 지각이 아니다")
    void lateBoundary() {
        long m = meeting(room, "COMPLETED", STARTS, ENDS);
        participant(m, a, STARTS.plusSeconds(300));
        participant(m, b, null);
        assertThat(adapter.countLate(room, STARTS.minusSeconds(1))).isZero();

        jdbc.update("update meeting_participants set arrived_at = ? where member_id = ?",
                Timestamp.from(STARTS.plusSeconds(301)), a);

        assertThat(adapter.countLate(room, STARTS.minusSeconds(1))).isEqualTo(1);
    }

    @Test
    @DisplayName("지각 횟수는 since 이후 시작한 회의만 센다")
    void lateCountsOnlyAfterSince() {
        long m = meeting(room, "COMPLETED", STARTS, ENDS);
        participant(m, a, STARTS.plusSeconds(900));

        assertThat(adapter.countLate(room, STARTS)).isEqualTo(1);
        assertThat(adapter.countLate(room, STARTS.plusSeconds(1))).isZero();
    }

    @Test
    @DisplayName("다른 방, 취소·예정 회의는 지각과 출석에서 제외한다")
    void excludesOtherRoomAndNotCompleted() {
        long other = VoteRows.room(jdbc);
        long otherMember = VoteRows.member(jdbc, other, "다은", "ACTIVE");
        participant(meeting(other, "COMPLETED", STARTS, ENDS), otherMember, STARTS.plusSeconds(900));
        participant(meeting(room, "CANCELLED", STARTS, ENDS), a, STARTS.plusSeconds(900));
        participant(meeting(room, "SCHEDULED", STARTS, ENDS), a, STARTS.plusSeconds(900));

        assertThat(adapter.countLate(room, STARTS.minusSeconds(1))).isZero();
        assertThat(adapter.attendance(room, STARTS, ENDS)).isEmpty();
    }

    @Test
    @DisplayName("기간은 종료 시각 기준이고 양 끝을 포함하며 밖의 회의는 제외한다")
    void periodIsByEndAndInclusive() {
        long inside = meeting(room, "COMPLETED", STARTS, ENDS);
        participant(inside, a, STARTS);
        participant(meeting(room, "COMPLETED", STARTS.plusSeconds(86400), ENDS.plusSeconds(86400)), a, STARTS);

        assertThat(adapter.attendance(room, ENDS, ENDS)).containsExactly(new AttendanceFact(inside, a, true));
        assertThat(adapter.attendance(room, ENDS.plusSeconds(1), ENDS.plusSeconds(3600))).isEmpty();
    }

    private long meeting(long roomId, String status, Instant starts, Instant ends) {
        return jdbc.queryForObject("insert into meetings (room_id, status, starts_at, ends_at, version, created_at, "
                + "updated_at) values (?, ?, ?, ?, 0, now(), now()) returning id", Long.class, roomId, status,
                Timestamp.from(starts), Timestamp.from(ends));
    }

    private void participant(long meetingId, long memberId, Instant arrivedAt) {
        jdbc.update("insert into meeting_participants (meeting_id, member_id, arrived_at, created_at, updated_at) "
                + "values (?, ?, ?, now(), now())", meetingId, memberId,
                arrivedAt == null ? null : Timestamp.from(arrivedAt));
    }
}
