/*
 * B 도메인 포트(RoomClockPort, ActiveRoomPort, RoomSettingsPort)가 A의 rooms 테이블을 읽는지 고정하는 통합 테스트(이슈 #49 작업 1).
 * 기준: task-1-brief, API 명세 1절(방 timezone으로 계산)과 A089(데모 방은 그 방의 roomNow만 이동).
 *
 * 구체 어댑터 클래스가 아니라 포트 인터페이스를 주입받는다. 실행 서버에서 실제로 선택되는 빈을 검증하기 위해서다.
 * 그래서 BFakePortConfig를 import하지 않는다.
 * 막으려는 것: 임시 어댑터(서버 시각, Asia/Seoul, 21:00, 빈 방 목록)가 남아 데모 시간 이동과 방 설정이
 * 반영되지 않거나 정기 점검이 아무 방도 돌지 않는 일, 없는 방에 기본값을 답하는 일, 닫힌 방을 점검하는 일.
 * 방은 실제 생성 서비스로 만든 뒤(방장 지연 제약 충족), 생성 API로 정할 수 없는 값만 SQL로 바꾼다.
 */
package com.teamplemate.room.port;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.port.AgentRunnerPort;
import com.teamplemate.agentrun.service.HourlyRunScheduler;
import com.teamplemate.complaint.port.RoomSettingsPort;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.ActiveRoomPort;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.user.service.UserService;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

// 스케줄러 Bean은 켜야만 만들어진다(테스트 기본값은 false)
@SpringBootTest(properties = "teamplemate.agent.scheduling-enabled=true")
@Import(PostgresTestConfig.class)
class RoomPortAdapterTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired RoomCreationService creation;
    @Autowired RoomClockPort roomClock;
    @Autowired ActiveRoomPort activeRooms;
    @Autowired RoomSettingsPort roomSettings;
    @Autowired HourlyRunScheduler scheduler;

    // 실행이 생긴 뒤 AI 서버를 부르지 않게 막는다. 이 테스트의 관심은 실행 행 생성까지다
    @MockitoBean AgentRunnerPort agentRunner;

    @BeforeEach
    void reset() {
        // 다른 테스트가 만든 방이 활성 방 목록에 섞이지 않게 비운다
        jdbc.execute("truncate table rooms, agent_runs cascade");
    }

    @Test
    @DisplayName("방의 timezone은 rooms.timezone에서 읽는다")
    void roomZoneComesFromRoom() {
        long roomId = room("America/New_York");

        assertThat(roomClock.roomZone(roomId)).isEqualTo(ZoneId.of("America/New_York"));
    }

    @Test
    @DisplayName("데모 방의 roomNow는 정확히 demo_clock_at이다")
    void demoRoomUsesDemoClock() {
        long roomId = room("Asia/Seoul");
        jdbc.update("UPDATE rooms SET is_demo = true, demo_clock_at = '2026-12-20T00:00:00Z' WHERE id = ?", roomId);

        assertThat(roomClock.roomNow(roomId)).isEqualTo(Instant.parse("2026-12-20T00:00:00Z"));
    }

    @Test
    @DisplayName("일반 방의 roomNow는 서버 시각이다")
    void normalRoomUsesSystemClock() {
        assertSystemNow(room("Asia/Seoul"));
    }

    @Test
    @DisplayName("데모 방이라도 demo_clock_at이 없으면 roomNow는 서버 시각이다")
    void demoRoomWithoutClockUsesSystemClock() {
        long roomId = room("Asia/Seoul");
        jdbc.update("UPDATE rooms SET is_demo = true, demo_clock_at = NULL WHERE id = ?", roomId);

        assertSystemNow(roomId);
    }

    @Test
    @DisplayName("고충 배치 시각은 rooms.complaint_batch_time에서 읽는다")
    void batchTimeComesFromRoom() {
        long roomId = room("Asia/Seoul");
        jdbc.update("UPDATE rooms SET complaint_batch_time = '19:30' WHERE id = ?", roomId);

        assertThat(roomSettings.complaintBatchTime(roomId)).isEqualTo(LocalTime.of(19, 30));
    }

    @Test
    @DisplayName("CLOSED 방은 활성 방 목록에 없고 IN_PROGRESS 방만 있다")
    void closedRoomIsNotActive() {
        long open = room("Asia/Seoul");
        long closed = room("Asia/Seoul");
        long laterOpen = room("Asia/Seoul");
        // 나중 방을 먼저 갱신한다. 정렬 없이 저장 순서대로 읽으면 순서가 뒤집혀 드러난다
        phase(laterOpen, "IN_PROGRESS");
        phase(closed, "CLOSED");
        phase(open, "IN_PROGRESS");

        assertThat(activeRooms.activeRoomIds()).containsExactly(open, laterOpen);
    }

    @Test
    @DisplayName("없는 방의 timezone, 현재 시각, 배치 시각 조회는 RESOURCE_NOT_FOUND다")
    void unknownRoomIsNotFound() {
        long unknown = Long.MAX_VALUE;

        assertSoftly(softly -> {
            Map<String, ThrowingCallable> calls = Map.of(
                    "roomZone", () -> roomClock.roomZone(unknown),
                    "roomNow", () -> roomClock.roomNow(unknown),
                    "complaintBatchTime", () -> roomSettings.complaintBatchTime(unknown));
            calls.forEach((name, call) -> softly.assertThatThrownBy(call).as(name)
                    .isInstanceOfSatisfying(ApiException.class,
                            e -> assertThat(e.code()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND)));
        });
    }

    @Test
    @DisplayName("정기 점검은 rooms의 열린 방에만 HOURLY 실행을 1개 만든다")
    void hourlyRunCreatedForOpenRoom() {
        long open = room("Asia/Seoul");
        long closed = room("Asia/Seoul");
        phase(open, "IN_PROGRESS");
        phase(closed, "CLOSED");

        scheduler.runHourly();

        List<Map<String, Object>> rows = jdbc.queryForList("SELECT room_id, trigger_kind FROM agent_runs");
        assertThat(rows).extracting(row -> row.get("room_id"), row -> row.get("trigger_kind"))
                .containsExactly(org.assertj.core.groups.Tuple.tuple(open, "HOURLY"));
    }

    /** roomNow가 호출 직전과 직후의 서버 시각 사이에 있는지 확인한다. */
    private void assertSystemNow(long roomId) {
        Instant before = Instant.now();
        Instant now = roomClock.roomNow(roomId);
        Instant after = Instant.now();

        assertThat(now).isBetween(before, after);
    }

    private long room(String timezone) {
        long owner = users.signIn("room-port-" + UUID.randomUUID(), "테스트");
        return Long.parseLong(creation.create(owner, UUID.randomUUID().toString(),
                        new RoomInput("포트 확인", OffsetDateTime.parse("2027-01-01T00:00:00Z"), timezone,
                                "방장별명", true, true))
                .body().id());
    }

    private void phase(long roomId, String phase) {
        jdbc.update("UPDATE rooms SET phase = ? WHERE id = ?", phase, roomId);
    }
}
