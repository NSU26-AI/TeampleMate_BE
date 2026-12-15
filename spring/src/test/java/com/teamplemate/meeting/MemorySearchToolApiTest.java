/*
 * A096 search_memory 내부 도구를 고정하는 통합 테스트(이슈 #91 Task 9).
 *
 * 기준: openapi Operation96Request(query 1자 이상, limit 1~10)·MemoryHit, API 명세 A096 "방 필터를 서비스가 강제".
 * 막으려는 잘못: 다른 방 회의 기억이 나오는 것, 다른 임베딩 모델로 만든 벡터와 거리를 비교하는 것,
 * 임베딩 서버 장애를 빈 결과로 숨기는 것, 응답에 저장 경로나 임베딩 같은 내부 값이 새는 것.
 * 벡터는 FakeEmbeddingClient에 등록한 4차원 값으로, 거리 순서를 손으로 계산할 수 있다.
 */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.meeting.port.FakeEmbeddingClient;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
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
@TestPropertySource(properties = "teamplemate.internal.service-token=" + MemorySearchToolApiTest.TOKEN)
class MemorySearchToolApiTest {

    static final String TOKEN = "test-internal-service-token";
    private static final String MODEL = FakeEmbeddingClient.DEFAULT_MODEL;

    private final JsonMapper json = new JsonMapper();
    private final MockMvc mvc;
    private final JdbcTemplate jdbc;
    private final FakeEmbeddingClient embeddings;

    private long room;
    private long otherRoom;
    private long run;
    private long otherRun;
    private long meeting;
    private long otherMeeting;

    @Autowired
    MemorySearchToolApiTest(WebApplicationContext context, JdbcTemplate jdbc, FakeEmbeddingClient embeddings) {
        this.mvc = mockMvcWithFilters(context);
        this.jdbc = jdbc;
        this.embeddings = embeddings;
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
        embeddings.clear();
        room = VoteRows.room(jdbc);
        otherRoom = VoteRows.room(jdbc);
        run = seedRun(room);
        otherRun = seedRun(otherRoom);
        meeting = meeting(room);
        otherMeeting = meeting(otherRoom);
        // 질문 "Q"의 벡터는 x축 방향이다
        embeddings.register("Q", 1f, 0f, 0f, 0f);
    }

    @Test
    @DisplayName("가까운 순서로 정렬해 돌려주고 limit만큼만 자른다")
    void ordersByDistance() throws Exception {
        chunk(room, meeting, "DECISION", 11, "먼 것", 1, MODEL, "[0,1,0,0]");
        chunk(room, meeting, "DECISION", 12, "가장 가까운 것", 2, MODEL, "[1,0,0,0]");
        chunk(room, meeting, "UTTERANCE", 13, "둘째로 가까운 것", 3, MODEL, "[1,1,0,0]");

        call(body(room, run, "Q", 2)).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].text").value("가장 가까운 것"))
                .andExpect(jsonPath("$[0].sourceType").value("DECISION"))
                .andExpect(jsonPath("$[0].sourceId").value("12"))
                .andExpect(jsonPath("$[0].meetingId").value(String.valueOf(meeting)))
                .andExpect(jsonPath("$[0].version").value(2))
                .andExpect(jsonPath("$[1].text").value("둘째로 가까운 것"))
                .andExpect(jsonPath("$[1].sourceType").value("UTTERANCE"));
    }

    @Test
    @DisplayName("limit을 안 보내면 5건이다")
    void defaultLimitIsFive() throws Exception {
        for (int i = 1; i <= 7; i++) {
            chunk(room, meeting, "DECISION", i, "결정" + i, 1, MODEL, "[1," + i + ",0,0]");
        }
        Map<String, Object> body = body(room, run, "Q", 5);
        body.remove("limit");

        call(body).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(5));
    }

    @Test
    @DisplayName("다른 방의 청크는 더 가까워도 절대 나오지 않는다")
    void otherRoomNeverReturned() throws Exception {
        chunk(otherRoom, otherMeeting, "DECISION", 21, "남의 방 결정", 1, MODEL, "[1,0,0,0]");
        chunk(room, meeting, "DECISION", 22, "우리 방 결정", 1, MODEL, "[0,1,0,0]");

        String text = call(body(room, run, "Q", 10)).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].text").value("우리 방 결정"))
                .andReturn().getResponse().getContentAsString();

        assertThat(text).doesNotContain("남의 방");
    }

    @Test
    @DisplayName("다른 방의 실행 ID로 부르면 403 INVALID_RUN_CAPABILITY")
    void runOfAnotherRoomRejected() throws Exception {
        call(body(room, otherRun, "Q", 5)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("INVALID_RUN_CAPABILITY"));
    }

    @Test
    @DisplayName("질문과 다른 임베딩 모델로 만든 청크는 제외한다")
    void otherModelExcluded() throws Exception {
        chunk(room, meeting, "DECISION", 31, "옛 모델 청크", 1, "old-model", "[1,0,0,0]");
        chunk(room, meeting, "DECISION", 32, "현재 모델 청크", 1, MODEL, "[0,1,0,0]");

        call(body(room, run, "Q", 10)).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].text").value("현재 모델 청크"));
    }

    @Test
    @DisplayName("limit 0과 11, 빈 query, 공백뿐인 query, 필수 필드 누락, 정의되지 않은 필드는 400")
    void invalidBodiesRejected() throws Exception {
        Map<String, Object> noQuery = body(room, run, "Q", 5);
        noQuery.remove("query");
        Map<String, Object> extra = body(room, run, "Q", 5);
        extra.put("memberId", "1");
        for (Map<String, Object> bad : List.of(body(room, run, "Q", 0), body(room, run, "Q", 11),
                body(room, run, "", 5), body(room, run, "   ", 5), noQuery, extra)) {
            call(bad).andExpect(status().isBadRequest());
        }
        // 경계값 1과 10은 통과한다
        call(body(room, run, "Q", 1)).andExpect(status().isOk());
        call(body(room, run, "Q", 10)).andExpect(status().isOk());
    }

    @Test
    @DisplayName("임베딩 서버 장애는 빈 결과가 아니라 503 DEPENDENCY_UNAVAILABLE이다")
    void embeddingFailureIsNotHidden() throws Exception {
        chunk(room, meeting, "DECISION", 41, "결정", 1, MODEL, "[1,0,0,0]");
        embeddings.fail(new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE));

        call(body(room, run, "Q", 5)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DEPENDENCY_UNAVAILABLE"));
    }

    @Test
    @DisplayName("색인된 기억이 없으면 빈 목록이다")
    void emptyWhenNothingIndexed() throws Exception {
        call(body(room, run, "Q", 5)).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    @DisplayName("Idempotency-Key가 없으면 400, 서비스 토큰이 틀리면 401")
    void headersRequired() throws Exception {
        mvc.perform(request(body(room, run, "Q", 5), "Bearer " + TOKEN, null)).andExpect(status().isBadRequest());
        mvc.perform(request(body(room, run, "Q", 5), "Bearer wrong", UUID.randomUUID().toString()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("응답 항목의 키는 MemoryHit 다섯 개뿐이다(임베딩, 방 ID, 모델명이 새지 않는다)")
    void responseKeysMatchMemoryHit() throws Exception {
        chunk(room, meeting, "DECISION", 51, "결정", 1, MODEL, "[1,0,0,0]");

        String text = call(body(room, run, "Q", 5)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        Map<String, Object> first = JsonPath.read(text, "$[0]");
        assertThat(first).containsOnlyKeys("sourceType", "sourceId", "meetingId", "text", "version");
    }

    @Test
    @DisplayName("호출은 search_memory 조회 step 1건으로 남는다")
    void recordsReadStep() throws Exception {
        call(body(room, run, "Q", 5)).andExpect(status().isOk());

        assertThat(jdbc.queryForList("select tool_name, is_write from agent_steps where run_id = ?", run))
                .singleElement().satisfies(row -> {
                    assertThat(row.get("tool_name")).isEqualTo("search_memory");
                    assertThat(row.get("is_write")).isEqualTo(false);
                });
    }

    // ---------- 준비용 도우미 ----------

    private long seedRun(long roomId) {
        return jdbc.queryForObject("insert into agent_runs (room_id, trigger_kind, trigger_key, status, "
                + "visibility, checkpoint_thread_id, created_at, updated_at) values (?, 'HOURLY', ?, 'QUEUED', "
                + "'TEAM', ?, now(), now()) returning id", Long.class, roomId, "seed-" + roomId, "room-" + roomId);
    }

    private long meeting(long roomId) {
        Instant starts = Instant.parse("2026-12-10T01:00:00Z");
        return jdbc.queryForObject("insert into meetings (room_id, status, starts_at, ends_at, version, created_at, "
                + "updated_at) values (?, 'COMPLETED', ?, ?, 0, now(), now()) returning id", Long.class, roomId,
                Timestamp.from(starts), Timestamp.from(starts.plusSeconds(3600)));
    }

    private void chunk(long roomId, long meetingId, String type, long sourceId, String text, int version,
            String model, String vector) {
        jdbc.update("insert into memory_chunks (room_id, meeting_id, source_type, source_id, text, version, "
                + "embedding_model, embedding) values (?, ?, ?, ?, ?, ?, ?, ?::vector)", roomId, meetingId, type,
                sourceId, text, version, model, vector);
    }

    private Map<String, Object> body(long roomId, long runId, String query, int limit) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", String.valueOf(runId));
        body.put("roomId", String.valueOf(roomId));
        body.put("query", query);
        body.put("limit", limit);
        return body;
    }

    private MockHttpServletRequestBuilder request(Map<String, Object> body, String authorization, String key)
            throws Exception {
        MockHttpServletRequestBuilder request = post("/internal/v1/tools/search_memory")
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
