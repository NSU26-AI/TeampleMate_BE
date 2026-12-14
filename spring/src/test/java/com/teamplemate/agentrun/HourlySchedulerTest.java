/*
 * 정기 점검(HOURLY) 실행 생성의 수용 기준을 고정하는 통합 테스트(이슈 #34 작업 7).
 * 대상: HourlyRunScheduler.runHourly(), ActiveRoomPort(A 소유 포트)와 기본 어댑터 UnavailableActiveRoomAdapter.
 * 기준: task-7-brief(방마다 start(roomId, HOURLY, 방 시계 기준 정각 ISO 문자열)), CLAUDE.md 7절(시연 재현성).
 *
 * 막으려는 것: 같은 시각의 점검이 실행을 중복 생성하는 일, 한 방의 오류가 다른 방의 점검을 막는 일,
 *              방 시계가 아닌 서버 시각으로 키를 만드는 일.
 * runHourly()는 @Scheduled가 부르는 메서드와 같다. 테스트는 정각을 기다리지 않고 직접 부른다.
 * 스케줄러를 켠 설정(scheduling-enabled=true)으로 Bean을 만든다. 테스트 기본값은 false다.
 */
package com.teamplemate.agentrun;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.service.HourlyRunScheduler;
import com.teamplemate.shared.port.FakeActiveRoomPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.shared.port.UnavailableActiveRoomAdapter;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = "teamplemate.agent.scheduling-enabled=true")
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class HourlySchedulerTest {

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    private static final long THIRD_ROOM = 3L;
    // 11:37:42 -> 정각으로 자르면 11:00:00
    private static final Instant NOW = Instant.parse("2026-12-14T11:37:42Z");
    private static final String NOW_KEY = "2026-12-14T11:00:00Z";

    private final JdbcTemplate jdbc;
    private final HourlyRunScheduler scheduler;
    private final FakeActiveRoomPort activeRooms;
    private final FakeRoomClockPort clock;
    private final UnavailableActiveRoomAdapter defaultAdapter;

    @Autowired
    HourlySchedulerTest(JdbcTemplate jdbc, HourlyRunScheduler scheduler, FakeActiveRoomPort activeRooms,
            FakeRoomClockPort clock, UnavailableActiveRoomAdapter defaultAdapter) {
        this.jdbc = jdbc;
        this.scheduler = scheduler;
        this.activeRooms = activeRooms;
        this.clock = clock;
        this.defaultAdapter = defaultAdapter;
    }

    @BeforeEach
    void reset() {
        jdbc.execute("truncate table agent_steps, agent_runs restart identity cascade");
        clock.clear();
        activeRooms.clear();
        for (long roomId : new long[] {ROOM, OTHER_ROOM, THIRD_ROOM}) {
            clock.setRoomNow(roomId, NOW);
            clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
        }
    }

    @Test
    @DisplayName("HOURLY: 활성 방이 2개면 TEAM 실행 2개가 QUEUED로 생기고, 키는 방 시계 기준 정각 ISO 문자열이다")
    void createsOneRunPerActiveRoom() {
        activeRooms.setActiveRoomIds(ROOM, OTHER_ROOM);

        scheduler.runHourly();

        List<Map<String, Object>> rows = jdbc.queryForList(
                "select room_id, trigger_kind, trigger_key, status, visibility from agent_runs order by room_id");
        assertThat(rows).hasSize(2);
        assertThat(rows).extracting(row -> row.get("room_id")).containsExactly(ROOM, OTHER_ROOM);
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.get("trigger_kind")).isEqualTo("HOURLY");
            assertThat(row.get("trigger_key")).isEqualTo(NOW_KEY);
            assertThat(row.get("status")).isEqualTo("QUEUED");
            assertThat(row.get("visibility")).isEqualTo("TEAM");
        });
    }

    @Test
    @DisplayName("같은 시각(같은 정각)에 다시 불러도 실행이 늘지 않는다(같은 키의 멱등)")
    void sameHourDoesNotDuplicate() {
        activeRooms.setActiveRoomIds(ROOM, OTHER_ROOM);
        scheduler.runHourly();

        // 같은 시간대 안에서 시계만 흘러도(11:59) 키는 같은 11:00이다
        clock.setRoomNow(ROOM, Instant.parse("2026-12-14T11:59:59Z"));
        clock.setRoomNow(OTHER_ROOM, Instant.parse("2026-12-14T11:59:59Z"));
        scheduler.runHourly();
        scheduler.runHourly();

        assertThat(count()).isEqualTo(2);
    }

    @Test
    @DisplayName("다른 시각(다음 정각)이면 방마다 새 실행이 생긴다")
    void nextHourCreatesNewRuns() {
        activeRooms.setActiveRoomIds(ROOM, OTHER_ROOM);
        scheduler.runHourly();

        clock.setRoomNow(ROOM, Instant.parse("2026-12-14T12:05:00Z"));
        clock.setRoomNow(OTHER_ROOM, Instant.parse("2026-12-14T12:05:00Z"));
        scheduler.runHourly();

        assertThat(count()).isEqualTo(4);
        assertThat(jdbc.queryForList("select distinct trigger_key from agent_runs order by trigger_key",
                String.class)).containsExactly("2026-12-14T11:00:00Z", "2026-12-14T12:00:00Z");
    }

    @Test
    @DisplayName("키는 서버 시각이 아니라 방 시계(데모 시각 이동 포함)로 만든다: 방마다 시각이 달라도 각자의 정각을 쓴다")
    void keyUsesEachRoomClock() {
        // 데모에서 두 번째 방만 시각을 옮긴 상황
        clock.setRoomNow(OTHER_ROOM, Instant.parse("2026-12-20T03:10:00Z"));
        activeRooms.setActiveRoomIds(ROOM, OTHER_ROOM);

        scheduler.runHourly();

        assertThat(keyOf(ROOM)).isEqualTo(NOW_KEY);
        assertThat(keyOf(OTHER_ROOM)).isEqualTo("2026-12-20T03:00:00Z");
    }

    @Test
    @DisplayName("한 방에서 실행 생성이 실패해도 다른 방의 실행 생성은 계속된다(방마다 예외 격리)")
    void failureInOneRoomDoesNotStopOthers() {
        // 두 번째 방은 방 시계 값이 없어 roomNow가 예외를 던진다(Fake 계약). 앞뒤 방은 정상이다
        clock.clear();
        clock.setRoomNow(ROOM, NOW);
        clock.setRoomNow(THIRD_ROOM, NOW);
        activeRooms.setActiveRoomIds(ROOM, OTHER_ROOM, THIRD_ROOM);

        // 예외가 스케줄러 밖으로 새면 다음 정각의 점검까지 영향을 줄 수 있으므로 던지지 않아야 한다
        scheduler.runHourly();

        assertThat(jdbc.queryForList("select room_id from agent_runs order by room_id", Long.class))
                .containsExactly(ROOM, THIRD_ROOM);
    }

    @Test
    @DisplayName("ActiveRoomPort 기본 구현(UnavailableActiveRoomAdapter)은 빈 목록이다")
    void defaultAdapterReturnsNoRooms() {
        assertThat(defaultAdapter.activeRoomIds()).isEmpty();
    }

    @Test
    @DisplayName("활성 방이 없으면(기본 어댑터와 같은 빈 목록) 실행이 하나도 생기지 않는다")
    void noActiveRoomsCreatesNoRuns() {
        activeRooms.clear();

        scheduler.runHourly();

        assertThat(count()).isZero();
    }

    private int count() {
        return jdbc.queryForObject("select count(*) from agent_runs", Integer.class);
    }

    private String keyOf(long roomId) {
        return jdbc.queryForObject("select trigger_key from agent_runs where room_id = ?", String.class, roomId);
    }
}
