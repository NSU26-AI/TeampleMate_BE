/*
 * A097 get_attendance_stats 내부 도구를 고정하는 통합 테스트(이슈 #91 Task 7).
 *
 * 기준: task-6-7-brief, openapi Operation97Request·AttendanceStats("지각 비율 분모와 미체크 수를 분리.
 * 멤버별 수치는 팀 메시지로 직렬화 금지"), PRD 지각 고충 근거.
 * 막으려는 잘못: 미체크가 지각 비율 분모에 섞이는 것, 응답에 팀원별 수치가 새는 것, 다른 방 회의가 섞이는 것,
 * 다른 방의 실행 ID로 부르는 것.
 * 시각: 회의는 2026-12-10 10:00(KST) 시작, 11:00 종료. 도구 호출 기간은 그날 전체다.
 */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.vote.VoteRows;
import jakarta.servlet.Filter;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.boot.web.servlet.ServletContextInitializerBeans;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
@TestPropertySource(properties = "teamplemate.internal.service-token=" + AttendanceStatsToolApiTest.TOKEN)
class AttendanceStatsToolApiTest {

    static final String TOKEN = "test-internal-service-token";

    private static final Instant STARTS = Instant.parse("2026-12-10T01:00:00Z");
    private static final Instant ENDS = Instant.parse("2026-12-10T02:00:00Z");
    private static final Instant FROM = Instant.parse("2026-12-10T00:00:00Z");
    private static final Instant TO = Instant.parse("2026-12-10T23:59:59Z");

    private final JsonMapper json = new JsonMapper();
    private final MockMvc mvc;
    private final JdbcTemplate jdbc;

    private long room;
    private long otherRoom;
    private long run;
    private long otherRun;
    private long a;
    private long b;
    private long c;

    @Autowired
    AttendanceStatsToolApiTest(WebApplicationContext context, JdbcTemplate jdbc) {
        this.mvc = mockMvcWithFilters(context);
        this.jdbc = jdbc;
    }

    // 실행 서버처럼 서비스 토큰 필터를 거치는 MockMvc
    private static MockMvc mockMvcWithFilters(WebApplicationContext context) {
        DefaultMockMvcBuilder builder = MockMvcBuilders.webAppContextSetup(context);
        for (ServletContextInitializer initializer : new ServletContextInitializerBeans(context)) {
            if (initializer instanceof FilterRegistrationBean<?> registration && registration.isEnabled()) {
                Filter filter = registration.getFilter();
                if (registration.getUrlPatterns().isEmpty()) {
                    builder.addFilters(filter);
                } else {
                    builder.addFilter(filter, registration.getUrlPatterns().toArray(String[]::new));
                }
            }
        }
        return builder.build();
    }

    @BeforeEach
    void seed() {
        VoteRows.clear(jdbc);
        room = VoteRows.room(jdbc);
        otherRoom = VoteRows.room(jdbc);
        a = VoteRows.member(jdbc, room, "가영", "ACTIVE");
        b = VoteRows.member(jdbc, room, "나영", "ACTIVE");
        c = VoteRows.member(jdbc, room, "다은", "ACTIVE");
        run = seedRun(room);
        otherRun = seedRun(otherRoom);
    }

    @Test
    @DisplayName("다섯 필드를 계산한다: 회의 수, 관측, 미체크, 지각(5분 1초), 평균 지연(관측된 도착만)")
    void computesFiveFields() throws Exception {
        long m = meeting(room, "COMPLETED", STARTS, ENDS);
        participant(m, a, STARTS.plusSeconds(300));   // 정확히 5분: 지각 아님, 지연 5.0
        participant(m, b, STARTS.plusSeconds(301));   // 5분 1초: 지각, 지연 5.0166..
        participant(m, c, null);                      // 미체크
        long m2 = meeting(room, "COMPLETED", STARTS.plusSeconds(7200), ENDS.plusSeconds(7200));
        participant(m2, a, STARTS.plusSeconds(7200 + 900)); // 15분 지각

        call(body(room, run)).andExpect(status().isOk())
                .andExpect(jsonPath("$.meetingCount").value(2))
                .andExpect(jsonPath("$.observedArrivalCount").value(3))
                .andExpect(jsonPath("$.unknownCount").value(1))
                .andExpect(jsonPath("$.lateCount").value(2))
                // (5.0 + 5.0166 + 15) / 3 = 8.339 -> 8.3
                .andExpect(jsonPath("$.averageDelayMinutes").value(8.3));
    }

    @Test
    @DisplayName("미체크는 observed와 late 분모에 들어가지 않고 unknownCount로만 센다. 관측이 없으면 평균 0.0")
    void uncheckedIsSeparated() throws Exception {
        long m = meeting(room, "COMPLETED", STARTS, ENDS);
        participant(m, a, null);
        participant(m, b, null);

        call(body(room, run)).andExpect(status().isOk())
                .andExpect(jsonPath("$.meetingCount").value(1))
                .andExpect(jsonPath("$.observedArrivalCount").value(0))
                .andExpect(jsonPath("$.unknownCount").value(2))
                .andExpect(jsonPath("$.lateCount").value(0))
                .andExpect(jsonPath("$.averageDelayMinutes").value(0.0));
    }

    @Test
    @DisplayName("시작 전에 도착한 사람은 지연 평균에서 빼고 관측 수에는 센다")
    void earlyArrivalIsNotInDelayAverage() throws Exception {
        long m = meeting(room, "COMPLETED", STARTS, ENDS);
        participant(m, a, STARTS.minusSeconds(600));
        participant(m, b, STARTS.plusSeconds(120));

        call(body(room, run)).andExpect(status().isOk())
                .andExpect(jsonPath("$.observedArrivalCount").value(2))
                .andExpect(jsonPath("$.lateCount").value(0))
                .andExpect(jsonPath("$.averageDelayMinutes").value(2.0));
    }

    @Test
    @DisplayName("응답은 다섯 필드뿐이고 팀원별 수치가 없다")
    void noPerMemberFields() throws Exception {
        long m = meeting(room, "COMPLETED", STARTS, ENDS);
        participant(m, a, STARTS.plusSeconds(900));

        String text = call(body(room, run)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        Map<String, Object> parsed = JsonPath.read(text, "$");
        assertThat(parsed).containsOnlyKeys("meetingCount", "observedArrivalCount", "unknownCount", "lateCount",
                "averageDelayMinutes");
        assertThat(text).doesNotContain(String.valueOf(a)).doesNotContain("가영");
    }

    @Test
    @DisplayName("다른 방, 취소·예정 회의, 기간 밖 회의는 세지 않는다")
    void excludesOtherRoomStatusAndPeriod() throws Exception {
        long om = VoteRows.member(jdbc, otherRoom, "라온", "ACTIVE");
        participant(meeting(otherRoom, "COMPLETED", STARTS, ENDS), om, STARTS.plusSeconds(900));
        participant(meeting(room, "CANCELLED", STARTS, ENDS), a, STARTS.plusSeconds(900));
        participant(meeting(room, "SCHEDULED", STARTS, ENDS), a, STARTS.plusSeconds(900));
        participant(meeting(room, "COMPLETED", STARTS.plusSeconds(864000), ENDS.plusSeconds(864000)), a, null);

        call(body(room, run)).andExpect(status().isOk())
                .andExpect(jsonPath("$.meetingCount").value(0))
                .andExpect(jsonPath("$.observedArrivalCount").value(0))
                .andExpect(jsonPath("$.unknownCount").value(0))
                .andExpect(jsonPath("$.lateCount").value(0));
    }

    @Test
    @DisplayName("참석자가 없는 완료 회의도 meetingCount에는 들어간다")
    void meetingWithoutParticipantsIsCounted() throws Exception {
        meeting(room, "COMPLETED", STARTS, ENDS);

        call(body(room, run)).andExpect(status().isOk())
                .andExpect(jsonPath("$.meetingCount").value(1))
                .andExpect(jsonPath("$.unknownCount").value(0));
    }

    @Test
    @DisplayName("서비스 토큰이 없거나 틀리면 401")
    void wrongTokenRejected() throws Exception {
        for (String authorization : List.of("", "Bearer wrong-token")) {
            mvc.perform(request(body(room, run), authorization, UUID.randomUUID().toString()))
                    .andExpect(status().isUnauthorized());
        }
    }

    @Test
    @DisplayName("다른 방의 실행 ID로 부르면 403 INVALID_RUN_CAPABILITY")
    void runOfAnotherRoomRejected() throws Exception {
        call(body(room, otherRun)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("INVALID_RUN_CAPABILITY"));
    }

    @Test
    @DisplayName("Idempotency-Key가 없으면 400")
    void missingIdempotencyKey() throws Exception {
        mvc.perform(request(body(room, run), "Bearer " + TOKEN, null)).andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("from이 to보다 늦거나, 필수 필드가 없거나, 정의되지 않은 필드가 있으면 400")
    void invalidBodiesRejected() throws Exception {
        Map<String, Object> reversed = body(room, run);
        reversed.put("from", TO.toString());
        reversed.put("to", FROM.toString());
        Map<String, Object> noTo = body(room, run);
        noTo.remove("to");
        Map<String, Object> extra = body(room, run);
        extra.put("memberId", "1");
        for (Map<String, Object> bad : List.of(reversed, noTo, extra)) {
            call(bad).andExpect(status().isBadRequest());
        }
    }

    @Test
    @DisplayName("호출은 get_attendance_stats 조회 step 1건으로 남는다")
    void recordsReadStep() throws Exception {
        call(body(room, run)).andExpect(status().isOk());

        assertThat(jdbc.queryForList("select tool_name, is_write from agent_steps where run_id = ?", run))
                .singleElement()
                .satisfies(row -> {
                    assertThat(row.get("tool_name")).isEqualTo("get_attendance_stats");
                    assertThat(row.get("is_write")).isEqualTo(false);
                });
    }

    // ---------------------------------------------------------------------------
    // 준비용 도우미
    // ---------------------------------------------------------------------------

    private long seedRun(long roomId) {
        return jdbc.queryForObject("insert into agent_runs (room_id, trigger_kind, trigger_key, status, "
                + "visibility, checkpoint_thread_id, created_at, updated_at) values (?, 'HOURLY', ?, 'QUEUED', "
                + "'TEAM', ?, now(), now()) returning id", Long.class, roomId, "seed-" + roomId, "room-" + roomId);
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

    private Map<String, Object> body(long roomId, long runId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", String.valueOf(runId));
        body.put("roomId", String.valueOf(roomId));
        body.put("from", FROM.toString());
        body.put("to", TO.toString());
        return body;
    }

    private MockHttpServletRequestBuilder request(Map<String, Object> body, String authorization, String key)
            throws Exception {
        MockHttpServletRequestBuilder request = post("/internal/v1/tools/get_attendance_stats")
                .header("Authorization", authorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body));
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return request;
    }

    private ResultActions call(Map<String, Object> body) throws Exception {
        return mvc.perform(request(body, "Bearer " + TOKEN, UUID.randomUUID().toString()));
    }
}
