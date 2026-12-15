/*
 * A103 propose_meeting 내부 도구를 고정하는 통합 테스트(이슈 #113).
 *
 * 기준: openapi Operation103Request(roomId, runId, reason, agendaItems)·Message, API 명세 A103
 * ("확정이 아닌 회의 제안 메시지", P1, AGENT_SERVICE, Idempotency-Key 필수).
 * 막으려는 잘못:
 *  - 회의를 "확정"한 것처럼 읽히는 메시지가 나가는 것(시간·장소가 정해지지 않은 제안일 뿐이다)
 *  - 비공개(고충) 실행이 팀 대화에 메시지를 내보내 제보 사실이 새는 것
 *  - 다른 방의 실행 ID로 이 방에 메시지를 남기는 것
 *  - 빈 이유·과도한 안건 수 같은 잘못된 입력이 저장되는 것
 *  - 쓰기 도구인데 판단 기록(agent_steps)에 쓰기로 남지 않아 쓰기 3회 한도에서 빠지는 것
 */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.vote.VoteRows;
import jakarta.servlet.Filter;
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
@TestPropertySource(properties = "teamplemate.internal.service-token=" + ProposeMeetingToolApiTest.TOKEN)
class ProposeMeetingToolApiTest {

    static final String TOKEN = "test-internal-service-token";

    private final JsonMapper json = new JsonMapper();
    private final MockMvc mvc;
    private final JdbcTemplate jdbc;

    private long room;
    private long otherRoom;
    private long run;
    private long otherRun;

    @Autowired
    ProposeMeetingToolApiTest(WebApplicationContext context, JdbcTemplate jdbc) {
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
        run = seedRun(room, "TEAM", null);
        otherRun = seedRun(otherRoom, "TEAM", null);
    }

    @Test
    @DisplayName("회의 제안은 에이전트가 보낸 SUMMARY 팀 메시지로 남고 응답이 Message 스키마와 같다")
    void postsProposalAsAgentSummaryMessage() throws Exception {
        call(body(room, run, "마감이 가까워 점검이 필요해요", List.of("진행 상황 공유", "남은 일 나누기")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roomId").value(String.valueOf(room)))
                .andExpect(jsonPath("$.senderKind").value("AGENT"))
                .andExpect(jsonPath("$.senderMemberId").doesNotExist())
                .andExpect(jsonPath("$.kind").value("SUMMARY"))
                .andExpect(jsonPath("$.traceAvailable").value(true))
                .andExpect(jsonPath("$.body").value(org.hamcrest.Matchers.containsString("마감이 가까워 점검이 필요해요")))
                .andExpect(jsonPath("$.body").value(org.hamcrest.Matchers.containsString("진행 상황 공유")))
                .andExpect(jsonPath("$.body").value(org.hamcrest.Matchers.containsString("남은 일 나누기")));

        // 팀 대화에 한 건이 남고, 어느 실행에서 나왔는지 연결된다(판단 기록 열람 F-14)
        assertThat(jdbc.queryForList("select kind, sender_kind, visibility, agent_run_id from messages "
                + "where room_id = ?", room)).singleElement().satisfies(row -> {
                    assertThat(row.get("kind")).isEqualTo("SUMMARY");
                    assertThat(row.get("sender_kind")).isEqualTo("AGENT");
                    assertThat(row.get("visibility")).isEqualTo("TEAM");
                    assertThat(row.get("agent_run_id")).isEqualTo(run);
                });
    }

    @Test
    @DisplayName("메시지는 '확정이 아닌 제안'임을 밝힌다 (시간·장소를 정했다고 읽히면 안 된다)")
    void bodyStatesItIsNotConfirmed() throws Exception {
        String text = call(body(room, run, "점검 회의가 필요해요", List.of("진행 확인")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(text).contains("제안").contains("확정이 아닙니다");
    }

    @Test
    @DisplayName("안건이 없어도(빈 배열) 이유만으로 제안할 수 있다")
    void emptyAgendaIsAllowed() throws Exception {
        call(body(room, run, "진행 상황을 맞춰 봐요", List.of())).andExpect(status().isOk());
    }

    @Test
    @DisplayName("호출은 propose_meeting 쓰기 step 1건으로 남는다 (쓰기 3회 한도에 센다)")
    void recordsWriteStep() throws Exception {
        call(body(room, run, "점검 회의가 필요해요", List.of("진행 확인"))).andExpect(status().isOk());

        assertThat(jdbc.queryForList("select tool_name, is_write from agent_steps where run_id = ?", run))
                .singleElement().satisfies(row -> {
                    assertThat(row.get("tool_name")).isEqualTo("propose_meeting");
                    assertThat(row.get("is_write")).isEqualTo(true);
                });
    }

    @Test
    @DisplayName("비공개(고충) 실행이 부르면 403 INVALID_RUN_CAPABILITY이고 팀 메시지는 남지 않는다")
    void privateRunRejected() throws Exception {
        long owner = VoteRows.owner(jdbc, room);
        long privateRun = seedRun(room, "PRIVATE", owner);

        call(body(room, privateRun, "점검 회의가 필요해요", List.of("진행 확인")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("INVALID_RUN_CAPABILITY"));

        assertThat(jdbc.queryForObject("select count(*) from messages where room_id = ?", Long.class, room))
                .isZero();
    }

    @Test
    @DisplayName("다른 방의 실행 ID로 부르면 403이고 어느 방에도 메시지가 남지 않는다")
    void runOfAnotherRoomRejected() throws Exception {
        call(body(room, otherRun, "점검 회의가 필요해요", List.of("진행 확인")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("INVALID_RUN_CAPABILITY"));

        assertThat(jdbc.queryForObject("select count(*) from messages", Long.class)).isZero();
    }

    @Test
    @DisplayName("서비스 토큰이 없거나 틀리면 401")
    void wrongTokenRejected() throws Exception {
        for (String authorization : List.of("", "Bearer wrong-token")) {
            mvc.perform(request(body(room, run, "이유", List.of()), authorization, UUID.randomUUID().toString()))
                    .andExpect(status().isUnauthorized());
        }
    }

    @Test
    @DisplayName("Idempotency-Key가 없으면 400")
    void missingIdempotencyKey() throws Exception {
        mvc.perform(request(body(room, run, "이유", List.of()), "Bearer " + TOKEN, null))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("이유가 비었거나, 안건이 11개이거나, 안건 문장이 비었거나 101자이거나, 정의되지 않은 필드가 있으면 400이고 저장하지 않는다")
    void invalidBodiesRejected() throws Exception {
        Map<String, Object> blankReason = body(room, run, "   ", List.of("안건"));
        Map<String, Object> tooManyItems = body(room, run, "이유", List.of("1", "2", "3", "4", "5", "6", "7", "8",
                "9", "10", "11"));
        Map<String, Object> blankItem = body(room, run, "이유", List.of(" "));
        Map<String, Object> longItem = body(room, run, "이유", List.of("가".repeat(101)));
        Map<String, Object> noAgenda = body(room, run, "이유", List.of());
        noAgenda.remove("agendaItems");
        Map<String, Object> extra = body(room, run, "이유", List.of());
        extra.put("memberId", "1");
        for (Map<String, Object> bad : List.of(blankReason, tooManyItems, blankItem, longItem, noAgenda, extra)) {
            call(bad).andExpect(status().isBadRequest());
        }

        assertThat(jdbc.queryForObject("select count(*) from messages where room_id = ?", Long.class, room))
                .isZero();
    }

    // ---------------------------------------------------------------------------
    // 준비용 도우미
    // ---------------------------------------------------------------------------

    private long seedRun(long roomId, String visibility, Long privateMemberId) {
        return jdbc.queryForObject("insert into agent_runs (room_id, trigger_kind, trigger_key, status, "
                + "visibility, private_member_id, checkpoint_thread_id, created_at, updated_at) values "
                + "(?, 'HOURLY', ?, 'QUEUED', ?, ?, ?, now(), now()) returning id", Long.class, roomId,
                "seed-" + UUID.randomUUID(), visibility, privateMemberId, "room-" + roomId + "-" + UUID.randomUUID());
    }

    private Map<String, Object> body(long roomId, long runId, String reason, List<String> agendaItems) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", String.valueOf(runId));
        body.put("roomId", String.valueOf(roomId));
        body.put("reason", reason);
        body.put("agendaItems", agendaItems);
        return body;
    }

    private MockHttpServletRequestBuilder request(Map<String, Object> body, String authorization, String key)
            throws Exception {
        MockHttpServletRequestBuilder request = post("/internal/v1/tools/propose_meeting")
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
