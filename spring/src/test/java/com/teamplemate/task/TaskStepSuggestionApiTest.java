/*
 * A060 할 일 세부 단계 제안(POST /api/v1/rooms/{roomId}/task-step-suggestions)의 통합 테스트(이슈 #70).
 * 기준: API 명세 A060("아직 저장하지 않는 제안"), openapi Operation60Request·Operation60Response,
 *       설계 2026-12-15-task-step-suggestions-design.md.
 *
 * HTTP는 MockMvc, DB는 Testcontainers의 PostgreSQL을 쓰고 AI 서버와 A 도메인 포트는 Fake로 바꿔 끼운다.
 * 제안은 저장하지 않으므로 Idempotency-Key를 보내지 않는다(openapi에 헤더가 없다).
 */
package com.teamplemate.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.task.dto.StepSuggestionRequest;
import com.teamplemate.task.dto.StepSuggestionResponse;
import com.teamplemate.task.port.FakeStepSuggestionPort;
import com.teamplemate.task.port.FakeStepSuggestionPort.Call;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class TaskStepSuggestionApiTest {

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    private static final long ME = 10L;

    private final JsonMapper json = new JsonMapper();
    private final MockMvc mvc;
    private final JdbcTemplate jdbc;
    private final FakeCurrentMemberPort currentMember;
    private final FakeStepSuggestionPort suggestions;

    @Autowired
    TaskStepSuggestionApiTest(WebApplicationContext context, JdbcTemplate jdbc,
            FakeCurrentMemberPort currentMember, FakeStepSuggestionPort suggestions) {
        this.mvc = MockMvcBuilders.webAppContextSetup(context).build();
        this.jdbc = jdbc;
        this.currentMember = currentMember;
        this.suggestions = suggestions;
    }

    @BeforeEach
    void reset() {
        jdbc.execute("truncate table task_rubric_links, task_events, task_steps, task_assignments, tasks "
                + "restart identity cascade");
        currentMember.clear();
        suggestions.clear();
        currentMember.signIn(ROOM, ME, false);
    }

    @Test
    @DisplayName("공백·빈 값·중복·500자 초과를 걸러 돌려주고 할 일과 단계는 저장하지 않는다")
    void returnsCleanedStepsWithoutSaving() throws Exception {
        suggestions.answer(List.of(" 자료 조사 ", "", "자료 조사", "가".repeat(501), "초안 작성"));

        perform(ROOM, "{\"title\":\"발표 자료\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stepTexts", contains("자료 조사", "초안 작성")))
                // openapi Operation60Response는 additionalProperties:false다
                .andExpect(jsonPath("$.length()").value(1));

        assertThat(count("tasks")).isZero();
        assertThat(count("task_steps")).isZero();
    }

    @Test
    @DisplayName("제목과 설명을 AI에 그대로 넘기고, 트랜잭션 밖에서 부른다")
    void passesInputOutsideTransaction() throws Exception {
        perform(ROOM, "{\"title\":\"발표 자료\",\"description\":\"10분 분량\"}").andExpect(status().isOk());

        // AI 응답을 기다리는 동안 DB 연결을 붙잡지 않아야 한다
        assertThat(suggestions.calls()).containsExactly(new Call(ROOM, "발표 자료", "10분 분량", false));
    }

    @Test
    @DisplayName("500자 단계는 남는다")
    void keepsStepOfMaxLength() throws Exception {
        String longest = "가".repeat(500);
        suggestions.answer(List.of(longest));

        perform(ROOM, "{\"title\":\"발표 자료\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stepTexts", contains(longest)));
    }

    @Test
    @DisplayName("단계 개수 상한은 없다(30개를 그대로 돌려준다)")
    void noUpperLimit() throws Exception {
        suggestions.answer(IntStream.range(0, 30).mapToObj(i -> "단계 " + i).toList());

        perform(ROOM, "{\"title\":\"발표 자료\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stepTexts.length()").value(30));
    }

    @Test
    @DisplayName("거르고 남는 단계가 없으면 503(빈 배열로 답하지 않는다)")
    void nothingLeftIsUnavailable() throws Exception {
        suggestions.answer(List.of("   ", "", "가".repeat(501)));

        assertUnavailable(perform(ROOM, "{\"title\":\"발표 자료\"}"));
    }

    @Test
    @DisplayName("AI 호출이 실패하면 503")
    void portFailureIsUnavailable() throws Exception {
        suggestions.fail(new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE));

        assertUnavailable(perform(ROOM, "{\"title\":\"발표 자료\"}"));
    }

    @Test
    @DisplayName("제목이 없거나 비었거나 공백뿐이거나 201자거나, 정의되지 않은 필드가 있으면 400이고 AI를 부르지 않는다")
    void invalidRequestIsRejected() throws Exception {
        for (String body : List.of(
                "{}",
                "{\"title\":null}",
                "{\"title\":\"\"}",
                "{\"title\":\"   \"}",
                json.writeValueAsString(Map.of("title", "가".repeat(201))),
                "{\"title\":\"발표 자료\",\"memberId\":\"10\"}")) {
            perform(ROOM, body)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }
        assertThat(suggestions.calls()).isEmpty();
    }

    @Test
    @DisplayName("200자 제목은 받는다")
    void acceptsTitleOfMaxLength() throws Exception {
        perform(ROOM, json.writeValueAsString(Map.of("title", "가".repeat(200)))).andExpect(status().isOk());
    }

    @Test
    @DisplayName("설명 20,000자는 받는다")
    void acceptsDescriptionOfMaxLength() throws Exception {
        perform(ROOM, json.writeValueAsString(Map.of("title", "발표 자료", "description", "가".repeat(20_000))))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("설명 20,001자는 400이고 AI를 부르지 않는다")
    void rejectsTooLongDescription() throws Exception {
        // API 명세의 "텍스트 20,000자" 제한. 긴 글이 그대로 모델에 전달되는 것을 막는다
        perform(ROOM, json.writeValueAsString(Map.of("title", "발표 자료", "description", "가".repeat(20_001))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        assertThat(suggestions.calls()).isEmpty();
    }

    @Test
    @DisplayName("503 응답 본문에는 제목이 없다")
    void unavailableBodyHidesTitle() throws Exception {
        suggestions.fail(new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE));

        String body = perform(ROOM, "{\"title\":\"응답에-남으면-안-되는-제목\"}")
                .andExpect(status().isServiceUnavailable())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertThat(body).contains("DEPENDENCY_UNAVAILABLE").doesNotContain("응답에-남으면-안-되는-제목");
    }

    @Test
    @DisplayName("구성원이 아닌 방은 403이고 AI를 부르지 않는다")
    void nonMemberIsForbidden() throws Exception {
        // OTHER_ROOM은 signIn 하지 않았으므로 구성원이 아닌 방이다
        perform(OTHER_ROOM, "{\"title\":\"발표 자료\"}")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        assertThat(suggestions.calls()).isEmpty();
    }

    @Test
    @DisplayName("인증하지 않은 요청은 401 그대로다")
    void unauthenticatedStays401() throws Exception {
        currentMember.signOut();

        perform(ROOM, "{\"title\":\"발표 자료\"}").andExpect(status().isUnauthorized());

        assertThat(suggestions.calls()).isEmpty();
    }

    @Test
    @DisplayName("요청·응답 DTO의 toString에는 제목·설명·단계 문장이 없다(DEBUG 로그 대비)")
    void dtoToStringHidesText() {
        assertThat(new StepSuggestionRequest("비밀제목", "비밀설명").toString()).doesNotContain("비밀");
        assertThat(new StepSuggestionResponse(List.of("비밀단계")).toString()).doesNotContain("비밀");
    }

    private ResultActions perform(long roomId, String body) throws Exception {
        return mvc.perform(post("/api/v1/rooms/{roomId}/task-step-suggestions", roomId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private static void assertUnavailable(ResultActions result) throws Exception {
        result.andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DEPENDENCY_UNAVAILABLE"));
    }

    private int count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
    }
}
