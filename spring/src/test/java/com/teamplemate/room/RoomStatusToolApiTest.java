/*
 * A090 get_room_status 내부 도구를 고정하는 통합 테스트(이슈 #113).
 *
 * 기준: openapi Operation90Request(roomId, runId)·AgentRoomState(room, assignment, milestones,
 * pendingDecisions, lastMeetingAt), PRD F-12("보류된 결정, 막힌 할 일, 가까운 마감·마일스톤, 마지막 회의 뒤
 * 경과 일수를 보고 회의 필요 여부를 정한다").
 *
 * 부분 구현 범위: 과제(assignments)와 마일스톤 테이블은 과제·계획 기능(A 담당)이 만든다. 아직 없으므로
 * assignment는 null, milestones는 빈 배열로 돌려준다. 그 테이블이 생기면 A 담당이 이 둘을 채운다.
 *
 * 막으려는 잘못:
 *  - 다른 방의 결정·회의가 섞여 들어오는 것
 *  - 확정되지 않은 회의록의 결정(초안)이나 이미 정한(DECIDED) 결정이 "보류"로 나가는 것
 *  - 예정이 아닌(취소·지난) 회의가 다음 회의로 나가는 것
 *  - 응답에 정해진 다섯 항목 밖의 값(팀원 ID 등)이 새는 것
 *  - 다른 방의 실행 ID로 부르는 것
 */
package com.teamplemate.room;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.teamplemate.BFakePortConfig;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.vote.VoteRows;
import jakarta.servlet.Filter;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
@TestPropertySource(properties = "teamplemate.internal.service-token=" + RoomStatusToolApiTest.TOKEN)
class RoomStatusToolApiTest {

    static final String TOKEN = "test-internal-service-token";

    private final JsonMapper json = new JsonMapper();
    private final MockMvc mvc;
    private final JdbcTemplate jdbc;
    // 방 시각 Fake. 값을 넣지 않은 방을 조회하면 예외가 나므로 seed()에서 이 방들의 "지금"을 넣는다.
    private final FakeRoomClockPort clock;

    private long room;
    private long otherRoom;
    private long run;
    private long otherRun;

    @Autowired
    RoomStatusToolApiTest(WebApplicationContext context, JdbcTemplate jdbc, FakeRoomClockPort clock) {
        this.mvc = mockMvcWithFilters(context);
        this.jdbc = jdbc;
        this.clock = clock;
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
        run = seedRun(room);
        otherRun = seedRun(otherRoom);
        // 테스트가 회의 시각을 Instant.now() 기준으로 만들므로 방의 "지금"도 실제 현재 시각으로 맞춘다.
        // "다음 회의"는 이 시각 이후의 SCHEDULED 회의만 센다(RoomMeetingStateAdapter.nextMeetingId).
        clock.setRoomNow(room, Instant.now());
        clock.setRoomNow(otherRoom, Instant.now());
    }

    @Test
    @DisplayName("방 정보, 보류된 결정, 마지막 회의 시각, 다음 회의를 돌려주고 과제·마일스톤은 비어 있다")
    void returnsRoomState() throws Exception {
        Instant last = Instant.now().minus(3, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        long done = meeting(room, "COMPLETED", last);
        long deferred = decision(done, "발표 순서는 다음에 정한다", "DEFERRED", true, null);
        long next = meeting(room, "SCHEDULED", Instant.now().plus(2, ChronoUnit.DAYS));

        call(body(room, run)).andExpect(status().isOk())
                .andExpect(jsonPath("$.room.id").value(String.valueOf(room)))
                .andExpect(jsonPath("$.room.phase").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.room.version").value(1))
                .andExpect(jsonPath("$.room.progressPercent").value(0))
                .andExpect(jsonPath("$.room.nextMeetingId").value(String.valueOf(next)))
                .andExpect(jsonPath("$.room.complaintBatchTime").value("21:00"))
                .andExpect(jsonPath("$.room.isDemo").value(false))
                .andExpect(jsonPath("$.assignment").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.milestones").isEmpty())
                .andExpect(jsonPath("$.pendingDecisions.length()").value(1))
                .andExpect(jsonPath("$.pendingDecisions[0].id").value(String.valueOf(deferred)))
                .andExpect(jsonPath("$.pendingDecisions[0].text").value("발표 순서는 다음에 정한다"))
                .andExpect(jsonPath("$.pendingDecisions[0].status").value("DEFERRED"))
                .andExpect(jsonPath("$.pendingDecisions[0].sourceUtteranceIds").isEmpty())
                .andExpect(jsonPath("$.pendingDecisions[0].conflictsWithId").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.lastMeetingAt").value(last.toString()));
    }

    @Test
    @DisplayName("회의가 하나도 없으면 lastMeetingAt과 nextMeetingId는 null, 보류 결정은 빈 배열이다")
    void emptyRoom() throws Exception {
        call(body(room, run)).andExpect(status().isOk())
                .andExpect(jsonPath("$.lastMeetingAt").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.room.nextMeetingId").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.pendingDecisions").isEmpty());
    }

    @Test
    @DisplayName("보류 결정은 확정된 회의록의 DEFERRED만이다: 초안(미확정)·DECIDED·다른 방은 뺀다")
    void pendingDecisionsOnlyConfirmedDeferredOfThisRoom() throws Exception {
        long m = meeting(room, "COMPLETED", Instant.now().minus(1, ChronoUnit.DAYS));
        long keep = decision(m, "보류 유지", "DEFERRED", true, null);
        decision(m, "아직 초안인 보류", "DEFERRED", false, null);
        decision(m, "이미 정한 결정", "DECIDED", true, null);
        long om = meeting(otherRoom, "COMPLETED", Instant.now().minus(1, ChronoUnit.DAYS));
        decision(om, "다른 방의 보류", "DEFERRED", true, null);

        call(body(room, run)).andExpect(status().isOk())
                .andExpect(jsonPath("$.pendingDecisions.length()").value(1))
                .andExpect(jsonPath("$.pendingDecisions[0].id").value(String.valueOf(keep)));
    }

    @Test
    @DisplayName("충돌하는 이전 결정이 있으면 conflictsWithId로 알린다")
    void conflictIsReported() throws Exception {
        long m = meeting(room, "COMPLETED", Instant.now().minus(5, ChronoUnit.DAYS));
        long before = decision(m, "예전에 정한 결정", "DECIDED", true, null);
        decision(m, "충돌하는 보류", "DEFERRED", true, before);

        call(body(room, run)).andExpect(status().isOk())
                .andExpect(jsonPath("$.pendingDecisions[0].conflictsWithId").value(String.valueOf(before)));
    }

    @Test
    @DisplayName("다음 회의는 앞으로 예정된(SCHEDULED) 회의 중 가장 빠른 것이다: 취소·지난 회의·다른 방은 뺀다")
    void nextMeetingIsEarliestUpcomingScheduled() throws Exception {
        meeting(room, "CANCELLED", Instant.now().plus(1, ChronoUnit.DAYS));
        meeting(room, "SCHEDULED", Instant.now().minus(1, ChronoUnit.DAYS));
        meeting(otherRoom, "SCHEDULED", Instant.now().plus(1, ChronoUnit.HOURS));
        long later = meeting(room, "SCHEDULED", Instant.now().plus(5, ChronoUnit.DAYS));
        long sooner = meeting(room, "SCHEDULED", Instant.now().plus(2, ChronoUnit.DAYS));

        call(body(room, run)).andExpect(status().isOk())
                .andExpect(jsonPath("$.room.nextMeetingId").value(String.valueOf(sooner)));
        assertThat(later).isNotEqualTo(sooner);
    }

    @Test
    @DisplayName("마지막 회의는 완료(COMPLETED)된 회의 중 가장 최근 것이다: 취소·예정 회의는 뺀다")
    void lastMeetingIsLatestCompleted() throws Exception {
        Instant older = Instant.now().minus(9, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        Instant newer = Instant.now().minus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        meeting(room, "COMPLETED", older);
        meeting(room, "COMPLETED", newer);
        meeting(room, "CANCELLED", Instant.now().minus(1, ChronoUnit.HOURS));
        meeting(room, "SCHEDULED", Instant.now().plus(1, ChronoUnit.DAYS));

        call(body(room, run)).andExpect(status().isOk())
                .andExpect(jsonPath("$.lastMeetingAt").value(newer.toString()));
    }

    @Test
    @DisplayName("응답의 최상위 항목은 room, assignment, milestones, pendingDecisions, lastMeetingAt뿐이다")
    void onlyDocumentedFields() throws Exception {
        String text = call(body(room, run)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        Map<String, Object> parsed = JsonPath.read(text, "$");
        assertThat(parsed).containsOnlyKeys("room", "assignment", "milestones", "pendingDecisions", "lastMeetingAt");
    }

    @Test
    @DisplayName("호출은 get_room_status 조회 step 1건으로 남는다")
    void recordsReadStep() throws Exception {
        call(body(room, run)).andExpect(status().isOk());

        assertThat(jdbc.queryForList("select tool_name, is_write from agent_steps where run_id = ?", run))
                .singleElement().satisfies(row -> {
                    assertThat(row.get("tool_name")).isEqualTo("get_room_status");
                    assertThat(row.get("is_write")).isEqualTo(false);
                });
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
    @DisplayName("필수 필드가 없거나 정의되지 않은 필드가 있으면 400")
    void invalidBodiesRejected() throws Exception {
        Map<String, Object> noRun = body(room, run);
        noRun.remove("runId");
        Map<String, Object> extra = body(room, run);
        extra.put("memberId", "1");
        for (Map<String, Object> bad : List.of(noRun, extra)) {
            call(bad).andExpect(status().isBadRequest());
        }
    }

    // ---------------------------------------------------------------------------
    // 준비용 도우미
    // ---------------------------------------------------------------------------

    private long seedRun(long roomId) {
        return jdbc.queryForObject("insert into agent_runs (room_id, trigger_kind, trigger_key, status, "
                + "visibility, checkpoint_thread_id, created_at, updated_at) values (?, 'HOURLY', ?, 'QUEUED', "
                + "'TEAM', ?, now(), now()) returning id", Long.class, roomId, "seed-" + roomId, "room-" + roomId);
    }

    /** 회의 한 건. 시작 한 시간 뒤 끝나는 회의로 넣는다. */
    private long meeting(long roomId, String status, Instant startsAt) {
        return jdbc.queryForObject("insert into meetings (room_id, status, starts_at, ends_at, version, created_at, "
                + "updated_at) values (?, ?, ?, ?, 0, now(), now()) returning id", Long.class, roomId, status,
                Timestamp.from(startsAt), Timestamp.from(startsAt.plusSeconds(3600)));
    }

    private long decision(long meetingId, String text, String status, boolean confirmed, Long conflictsWithId) {
        return jdbc.queryForObject("insert into decisions (meeting_id, text, status, conflicts_with_id, "
                + "source_utterance_ids, confirmed, created_at, updated_at) values (?, ?, ?, ?, '[]'::jsonb, ?, "
                + "now(), now()) returning id", Long.class, meetingId, text, status, conflictsWithId, confirmed);
    }

    private Map<String, Object> body(long roomId, long runId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", String.valueOf(runId));
        body.put("roomId", String.valueOf(roomId));
        return body;
    }

    private MockHttpServletRequestBuilder request(Map<String, Object> body, String authorization, String key)
            throws Exception {
        MockHttpServletRequestBuilder request = post("/internal/v1/tools/get_room_status")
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
