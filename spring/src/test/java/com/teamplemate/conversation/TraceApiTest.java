/*
 * 메시지 판단 기록 조회(A078)의 수용 기준을 고정하는 통합 테스트(이슈 #28 작업 7).
 * 대상: GET /api/v1/rooms/{roomId}/messages/{messageId}/trace
 * 기준: task-7-brief, PRD F-14, API 명세 A078, openapi Trace.
 *
 * 순서·결과 문장을 마음대로 만들 수 있게 실행(agent_runs), 호출(agent_steps), 메시지는 SQL로 직접 넣는다.
 * 도구가 남긴 기록이 실제로 이어지는지는 send_message 를 거치는 테스트 1건으로 확인한다.
 * 거절 테스트는 $.code 까지 확인한다(엔드포인트가 없어서 나는 404와 구분하려는 것이다).
 */
package com.teamplemate.conversation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import jakarta.servlet.Filter;
import java.time.Instant;
import java.time.ZoneId;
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
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
@TestPropertySource(properties = "teamplemate.internal.service-token=" + TraceApiTest.TOKEN)
class TraceApiTest {

    static final String TOKEN = "test-internal-service-token";

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    private static final long ME = 10L;
    private static final long MATE = 11L;

    private final MockMvc mvc;
    private final JdbcTemplate jdbc;
    private final FakeCurrentMemberPort currentMember;
    private final FakeRoomClockPort clock;

    // 방 안의 메시지 순번은 겹칠 수 없어 테스트마다 1부터 센다
    private long sequence;

    @Autowired
    TraceApiTest(WebApplicationContext context, JdbcTemplate jdbc, FakeCurrentMemberPort currentMember,
            FakeRoomClockPort clock) {
        this.mvc = mockMvcWithFilters(context);
        this.jdbc = jdbc;
        this.currentMember = currentMember;
        this.clock = clock;
    }

    // 실행 서버처럼 등록된 필터(서비스 토큰 등)를 거치는 MockMvc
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
    void reset() {
        jdbc.execute("truncate table followups, messages, agent_steps, agent_runs, task_rubric_links, "
                + "task_events, task_steps, task_assignments, tasks restart identity cascade");
        currentMember.clear();
        clock.clear();
        sequence = 0;
        for (long roomId : new long[] {ROOM, OTHER_ROOM}) {
            clock.setRoomNow(roomId, Instant.parse("2026-12-14T00:00:00Z"));
            clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
        }
        currentMember.signIn(ROOM, ME, false);
    }

    // ---------------------------------------------------------------------------
    // 성공: 내용
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("F-14: 트리거, 호출 순번대로의 도구·이유·결과, 최종 행동을 돌려주고 review는 null")
    void stepsInSequenceOrder() throws Exception {
        long runId = teamRun("HOURLY");
        // 저장 순서가 아니라 sequence 순서로 나와야 한다
        step(runId, 3, "send_message", "담당자에게 물었습니다.", "OK", true);
        step(runId, 1, "list_risky_tasks", "위험한 할 일을 찾았습니다.", "OK", false);
        step(runId, 2, "send_message", "먼저 다른 사람에게 물으려 했습니다.", "FOLLOWUP_LIMIT", true);

        trace(ROOM, teamMessage(runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.trigger").value("HOURLY"))
                .andExpect(jsonPath("$.steps.length()").value(3))
                .andExpect(jsonPath("$.steps[0].sequence").value(1))
                .andExpect(jsonPath("$.steps[0].tool").value("list_risky_tasks"))
                .andExpect(jsonPath("$.steps[0].reasonSummary").value("위험한 할 일을 찾았습니다."))
                .andExpect(jsonPath("$.steps[0].resultSummary").value("성공"))
                .andExpect(jsonPath("$.steps[1].sequence").value(2))
                .andExpect(jsonPath("$.steps[1].resultSummary").value("거절: FOLLOWUP_LIMIT"))
                .andExpect(jsonPath("$.steps[2].sequence").value(3))
                .andExpect(jsonPath("$.finalAction").value("담당자에게 물었습니다."))
                .andExpect(jsonPath("$.review").value((Object) null));
    }

    @Test
    @DisplayName("finalAction은 마지막으로 성공한 쓰기 단계의 이유다(뒤의 거절된 쓰기·성공한 읽기는 제외)")
    void finalActionIsLastSuccessfulWrite() throws Exception {
        long runId = teamRun("REPLY");
        step(runId, 1, "send_message", "첫 번째 쓰기", "OK", true);
        step(runId, 2, "save_reply_class", "두 번째 쓰기", "OK", true);
        step(runId, 3, "send_message", "거절된 쓰기", "FOLLOWUP_LIMIT", true);
        step(runId, 4, "get_task_detail", "마지막 읽기", "OK", false);

        trace(ROOM, teamMessage(runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.trigger").value("REPLY"))
                .andExpect(jsonPath("$.finalAction").value("두 번째 쓰기"));
    }

    @Test
    @DisplayName("성공한 쓰기가 없으면 finalAction은 ‘추가 행동 없음’")
    void noSuccessfulWrite() throws Exception {
        long runId = teamRun("HOURLY");
        step(runId, 1, "list_risky_tasks", "읽기만 성공", "OK", false);
        step(runId, 2, "send_message", "거절된 쓰기", "FOLLOWUP_LIMIT", true);

        trace(ROOM, teamMessage(runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.finalAction").value("추가 행동 없음"));
    }

    @Test
    @DisplayName("응답에는 openapi Trace 필드만 있고 내부 ID·입력 원문·메시지 본문이 없다")
    void noInternalIdsOrRawInput() throws Exception {
        long runId = teamRun("HOURLY");
        step(runId, 1, "send_message", "담당자에게 물었습니다.", "OK", true);
        jdbc.update("update agent_steps set public_input_summary = '{\"text\":\"입력원문표식\"}'::jsonb, "
                + "public_output_summary = '{\"text\":\"출력원문표식\"}'::jsonb where run_id = ?", runId);
        jdbc.update("update agent_runs set public_summary = '실행요약표식' where id = ?", runId);

        String body = trace(ROOM, teamMessage(runId))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<Map<String, Object>>read(body, "$"))
                .containsOnlyKeys("trigger", "steps", "finalAction", "review");
        assertThat(JsonPath.<Map<String, Object>>read(body, "$.steps[0]"))
                .containsOnlyKeys("sequence", "tool", "reasonSummary", "resultSummary");
        // trigger_key, 체크포인트 ID, 원문 요약 칸, 메시지 본문은 어떤 형태로도 나가지 않는다
        String triggerKey = jdbc.queryForObject("select trigger_key from agent_runs where id = ?",
                String.class, runId);
        assertThat(body).doesNotContain(triggerKey, "thread-", "입력원문표식", "출력원문표식",
                "실행요약표식", "메시지본문표식");
    }

    @Test
    @DisplayName("F-14: send_message가 남긴 메시지에서 그 실행의 판단 기록을 열 수 있다")
    void traceOfToolMessage() throws Exception {
        long runId = teamRun("HOURLY");
        String request = """
                {"roomId":"%d","runId":"%d","kind":"SUMMARY","text":"진행 요약입니다.",
                 "reasonSummary":"진행 상황을 정리해 알렸습니다."}""".formatted(ROOM, runId);
        String sent = mvc.perform(post("/internal/v1/tools/send_message")
                        .header("Authorization", "Bearer " + TOKEN)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(request))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        trace(ROOM, Long.parseLong(JsonPath.read(sent, "$.id")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.steps.length()").value(1))
                .andExpect(jsonPath("$.steps[0].tool").value("send_message"))
                .andExpect(jsonPath("$.steps[0].resultSummary").value("성공"))
                .andExpect(jsonPath("$.finalAction").value("진행 상황을 정리해 알렸습니다."));
    }

    // ---------------------------------------------------------------------------
    // 접근 제어
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("본인의 PRIVATE 메시지는 본인의 PRIVATE 실행 기록을 볼 수 있다")
    void ownerSeesPrivateRun() throws Exception {
        long runId = privateRun("COMPLAINT_BATCH", ME);
        step(runId, 1, "get_task_detail", "할 일을 확인했습니다.", "OK", false);

        trace(ROOM, privateMessage(runId, ME))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.steps.length()").value(1));
    }

    @Test
    @DisplayName("실행이 없는 메시지와 없는 메시지는 404")
    void messageWithoutRunNotFound() throws Exception {
        assertNotFound(trace(ROOM, teamMessage(null)));
        assertNotFound(trace(ROOM, 999_999L));
    }

    @Test
    @DisplayName("URL의 방과 메시지의 방이 다르면 두 방의 구성원이어도 404")
    void otherRoomMessageNotFound() throws Exception {
        currentMember.signIn(OTHER_ROOM, ME, false);
        long runId = insertRun(OTHER_ROOM, "HOURLY", "TEAM", null);
        long messageId = insertMessage(OTHER_ROOM, "TEAM", null, runId);

        assertNotFound(trace(ROOM, messageId));
        // 같은 메시지를 제 방 URL로 부르면 보인다
        trace(OTHER_ROOM, messageId).andExpect(status().isOk());
    }

    @Test
    @DisplayName("타인의 PRIVATE 메시지는 404(존재를 숨긴다)")
    void otherMembersPrivateMessageHidden() throws Exception {
        assertNotFound(trace(ROOM, privateMessage(teamRun("HOURLY"), MATE)));
    }

    @Test
    @DisplayName("팀 메시지라도 타인의 PRIVATE 실행이면 404")
    void otherMembersPrivateRunHidden() throws Exception {
        long runId = privateRun("REPLY", MATE);
        step(runId, 1, "get_task_detail", "비공개 판단", "OK", false);

        assertNotFound(trace(ROOM, teamMessage(runId)));
    }

    @Test
    @DisplayName("팀 메시지의 실행이 고충 일괄 처리(COMPLAINT_BATCH)면 404로 고충 존재를 숨긴다")
    void complaintRunHiddenInTeamView() throws Exception {
        for (long runId : new long[] {teamRun("COMPLAINT_BATCH"), privateRun("COMPLAINT_BATCH", MATE)}) {
            step(runId, 1, "create_rule_vote", "규칙을 제안했습니다.", "OK", true);
            assertNotFound(trace(ROOM, teamMessage(runId)));
        }
    }

    @Test
    @DisplayName("고충 일괄 처리 실행의 팀 메시지는 대화 조회에서도 traceAvailable이 false다")
    void complaintRunNotAdvertisedInTeamList() throws Exception {
        teamMessage(teamRun("HOURLY"));
        teamMessage(teamRun("COMPLAINT_BATCH"));

        String body = mvc.perform(get("/api/v1/rooms/{roomId}/messages", ROOM))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // 최신순: 고충 실행 메시지, 정기 점검 메시지
        assertThat(JsonPath.<List<Boolean>>read(body, "$.items[*].traceAvailable")).containsExactly(false, true);
    }

    @Test
    @DisplayName("방 구성원이 아니면 403")
    void nonMemberRejected() throws Exception {
        long messageId = teamMessage(teamRun("HOURLY"));
        currentMember.clear();
        currentMember.signIn(OTHER_ROOM, ME, false);

        trace(ROOM, messageId).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    // ---------------------------------------------------------------------------
    // 준비·요청·단언 도우미
    // ---------------------------------------------------------------------------

    private long teamRun(String trigger) {
        return insertRun(ROOM, trigger, "TEAM", null);
    }

    private long privateRun(String trigger, long ownerId) {
        return insertRun(ROOM, trigger, "PRIVATE", ownerId);
    }

    private long insertRun(long roomId, String trigger, String visibility, Long ownerId) {
        return jdbc.queryForObject("insert into agent_runs (room_id, trigger_kind, trigger_key, status, visibility, "
                + "private_member_id, checkpoint_thread_id, created_at, updated_at) "
                + "values (?, ?, ?, 'RUNNING', ?, ?, ?, now(), now()) returning id",
                Long.class, roomId, trigger, UUID.randomUUID().toString(), visibility, ownerId,
                "thread-" + roomId);
    }

    private void step(long runId, int order, String tool, String reason, String resultCode, boolean write) {
        jdbc.update("insert into agent_steps (run_id, sequence, tool_name, reason_summary, result_code, is_write, "
                + "created_at, updated_at) values (?, ?, ?, ?, ?, ?, now(), now())",
                runId, order, tool, reason, resultCode, write);
    }

    private long teamMessage(Long runId) {
        return insertMessage(ROOM, "TEAM", null, runId);
    }

    private long privateMessage(long runId, long ownerId) {
        return insertMessage(ROOM, "PRIVATE", ownerId, runId);
    }

    private long insertMessage(long roomId, String visibility, Long ownerId, Long runId) {
        return jdbc.queryForObject("insert into messages (room_id, visibility, private_member_id, sender_kind, kind, "
                + "body, agent_run_id, sequence, created_at, updated_at) "
                + "values (?, ?, ?, 'AGENT', ?, '메시지본문표식', ?, ?, now(), now()) returning id",
                Long.class, roomId, visibility, ownerId,
                "PRIVATE".equals(visibility) ? "PRIVATE_REPLY" : "CHAT", runId, ++sequence);
    }

    private ResultActions trace(long roomId, long messageId) throws Exception {
        return mvc.perform(get("/api/v1/rooms/{roomId}/messages/{messageId}/trace", roomId, messageId));
    }

    private void assertNotFound(ResultActions result) throws Exception {
        result.andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }
}
