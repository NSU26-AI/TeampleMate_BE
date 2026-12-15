package com.teamplemate.job;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.job.entity.AsyncJob;
import com.teamplemate.job.repository.JobRepository;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Import(PostgresTestConfig.class)
class TimetableJobApiTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService rooms;
    @MockitoSpyBean JobRepository jobs;
    @LocalServerPort int port;
    private long owner;
    private long other;
    private long job;

    @BeforeEach
    void setup() {
        owner = users.signIn("job-owner-" + UUID.randomUUID(), "작업주인");
        other = users.signIn("job-other-" + UUID.randomUUID(), "다른사람");
        job = jobs.saveAndFlush(AsyncJob.timetable(owner, 42)).getId();
    }

    @ParameterizedTest
    @ValueSource(strings = {"QUEUED", "RUNNING", "SUCCEEDED", "FAILED"})
    void returnsExactlyTheJobContractForEveryStatusWithoutChangingData(String status) throws Exception {
        jdbc.update("UPDATE jobs SET status = ?, stage = 'EXTRACT', error_code = 'EXTRACTION_FAILED', attempt = 1 WHERE id = ?", status, job);
        var before = jdbc.queryForMap("SELECT * FROM jobs WHERE id = ?", job);
        var response = request(Long.toString(job), owner).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(Long.toString(job)))
                .andExpect(jsonPath("$.kind").value("TIMETABLE_PARSE"))
                .andExpect(jsonPath("$.status").value(status))
                .andExpect(jsonPath("$.resourceType").value("TIMETABLE"))
                .andExpect(jsonPath("$.resourceId").value("42"))
                .andExpect(jsonPath("$.manualEntryAvailable").value(status.equals("FAILED")))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andReturn().getResponse();
        var body = json.readTree(response.getContentAsString());
        assertThat(body.size()).isEqualTo(8);
        assertThat(body.get("id").isString()).isTrue();
        assertThat(body.get("resourceId").isString()).isTrue();
        assertThat(body.get("errorCode").isNull()).isEqualTo(!status.equals("FAILED"));
        assertThat(body.get("stage").isNull()).isEqualTo(status.equals("QUEUED"));
        assertThat(jdbc.queryForMap("SELECT * FROM jobs WHERE id = ?", job)).isEqualTo(before);
    }

    @Test
    void noResultMeansNullResourceFieldsAndNoManualEntry() throws Exception {
        jdbc.update("UPDATE jobs SET status = 'FAILED', resource_id = NULL WHERE id = ?", job);
        var body = json.readTree(request(Long.toString(job), owner).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(body.get("resourceId").isNull()).isTrue();
        assertThat(body.get("resourceType").isNull()).isTrue();
        assertThat(body.get("stage").isNull()).isTrue();
        assertThat(body.get("errorCode").asString()).isEqualTo("INTERNAL_ERROR");
        assertThat(body.get("manualEntryAvailable").asBoolean()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"EXTRACTION_FAILED", "NO_VALID_CONTENT", "DEPENDENCY_UNAVAILABLE", "INTERNAL_ERROR"})
    void exposesOnlyApprovedFailureCodes(String code) throws Exception {
        jdbc.update("UPDATE jobs SET status = 'FAILED', error_code = ? WHERE id = ?", code, job);
        request(Long.toString(job), owner).andExpect(status().isOk()).andExpect(jsonPath("$.errorCode").value(code));
    }

    @Test
    void arbitraryProviderTextAndPathsAreRedacted() throws Exception {
        jdbc.update("UPDATE jobs SET status = 'FAILED', stage = '/private/bucket/token', error_code = 'secret-key provider failure' WHERE id = ?", job);
        var result = request(Long.toString(job), owner).andExpect(status().isOk())
                .andExpect(jsonPath("$.errorCode").value("INTERNAL_ERROR")).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(result).get("stage").isNull()).isTrue();
        assertThat(result).doesNotContain("private", "bucket", "token", "secret-key", "provider");
    }

    @ParameterizedTest
    @ValueSource(strings = {"CONVERT", "STT", "EXTRACT", "ASSIGN"})
    void exposesDocumentedStageIdentifiersOnly(String stage) throws Exception {
        jdbc.update("UPDATE jobs SET status = 'RUNNING', stage = ? WHERE id = ?", stage, job);
        request(Long.toString(job), owner).andExpect(status().isOk()).andExpect(jsonPath("$.stage").value(stage));
    }

    @Test
    void foreignAndMissingJobsUseTheSamePublicErrorAndSpoofingFails() throws Exception {
        var foreign = error(request(Long.toString(job), other), 404, "RESOURCE_NOT_FOUND");
        var missing = error(request("9223372036854775807", owner), 404, "RESOURCE_NOT_FOUND");
        assertThat(json.readTree(foreign).get("message")).isEqualTo(json.readTree(missing).get("message"));
        error(mvc.perform(get(path()).header("Authorization", bearer(other)).header("X-User-Id", owner)
                .param("ownerUserId", Long.toString(owner))), 404, "RESOURCE_NOT_FOUND");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "01", "+1", "1.0", "abc", "9223372036854775808", "10000000000000000000"})
    void rejectsNoncanonicalOrOverflowingIds(String id) throws Exception {
        error(request(id, owner), 400, "VALIDATION_ERROR");
    }

    @Test
    void rejectsAnonymousInvalidJwtMissingUserAndWithdrawnUser() throws Exception {
        error(mvc.perform(get(path())), 401, "UNAUTHENTICATED");
        error(mvc.perform(get(path()).header("Authorization", "Bearer invalid")), 401, "UNAUTHENTICATED");
        error(request(Long.toString(job), Long.MAX_VALUE), 401, "UNAUTHENTICATED");
        jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", owner);
        error(request(Long.toString(job), owner), 401, "UNAUTHENTICATED");
    }

    @ParameterizedTest
    // MEETING_PROCESS는 뺐다: API 명세 A010상 팀 회의 정리 작업은 방 멤버가 조회하므로 방장도 404가 아니다.
    // 그 정책은 job/MeetingJobQueryTest가 고정한다.
    @ValueSource(strings = {"ASSIGNMENT_PARSE", "PLAN", "REPORT_PDF"})
    void doesNotGrantGroupJobAccessThroughPrivateOwnerRules(String kind) throws Exception {
        long room = Long.parseLong(rooms.create(owner, UUID.randomUUID().toString(), new RoomInput("작업 권한 방",
                OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장", true, true)).body().id());
        jdbc.update("UPDATE jobs SET kind = ?, room_id = ? WHERE id = ?", kind, room, job);
        error(request(Long.toString(job), owner), 404, "RESOURCE_NOT_FOUND");
        error(request(Long.toString(job), other), 404, "RESOURCE_NOT_FOUND");
    }

    @Test
    void bigintIdentifiersRemainExactStringsBeyondJavascriptIntegerRange() throws Exception {
        long largeId = 9007199254740993L;
        jdbc.update("""
                INSERT INTO jobs(id, owner_user_id, kind, resource_id, status, attempt, created_at, updated_at)
                OVERRIDING SYSTEM VALUE
                SELECT ?, owner_user_id, kind, ?, status, attempt, created_at, updated_at FROM jobs WHERE id = ?
                """, largeId, largeId, job);
        request(Long.toString(largeId), owner).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("9007199254740993"))
                .andExpect(jsonPath("$.resourceId").value("9007199254740993"));
    }

    @Test
    void repeatedPollingSeesCommittedChangesAndDoesNotMutateTheJob() throws Exception {
        request(Long.toString(job), owner).andExpect(jsonPath("$.status").value("QUEUED"));
        jdbc.update("UPDATE jobs SET status = 'RUNNING', stage = 'EXTRACT' WHERE id = ?", job);
        request(Long.toString(job), owner).andExpect(jsonPath("$.status").value("RUNNING"));
        var before = jdbc.queryForMap("SELECT * FROM jobs WHERE id = ?", job);
        request(Long.toString(job), owner).andExpect(status().isOk());
        assertThat(jdbc.queryForMap("SELECT * FROM jobs WHERE id = ?", job)).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"status = 'UNKNOWN'", "kind = 'UNKNOWN'", "attempt = -1", "resource_id = 0", "room_id = 999999999"})
    void databaseRejectsInvalidJobRows(String assignment) {
        assertThatThrownBy(() -> jdbc.update("UPDATE jobs SET " + assignment + " WHERE id = ?", job))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void unexpectedStorageFailureReturnsSafeCommonError() throws Exception {
        doThrow(new DataAccessResourceFailureException("password=private-provider-detail"))
                .when(jobs).findByIdAndOwnerUserId(job, owner);
        var result = error(request(Long.toString(job), owner), 500, "INTERNAL_ERROR");
        assertThat(result).doesNotContain("password", "private", "provider", "detail");
    }

    @Test
    void actualHttpReturnsJsonWithPrivateCachePolicyAndSameForeignDenial() throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            var own = http.send(httpRequest(owner), HttpResponse.BodyHandlers.ofString());
            assertThat(own.statusCode()).isEqualTo(200);
            assertThat(own.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
            assertThat(own.headers().firstValue("Cache-Control")).contains("no-store");
            assertThat(json.readTree(own.body()).get("id").asString()).isEqualTo(Long.toString(job));
            var foreign = http.send(httpRequest(other), HttpResponse.BodyHandlers.ofString());
            assertThat(foreign.statusCode()).isEqualTo(404);
            assertThat(json.readTree(foreign.body()).get("code").asString()).isEqualTo("RESOURCE_NOT_FOUND");
        }
    }

    private String path() { return "/api/v1/jobs/" + job; }
    private String bearer(long userId) { return "Bearer " + tokens.issue(userId).accessToken(); }
    private ResultActions request(String id, long userId) throws Exception {
        return mvc.perform(get("/api/v1/jobs/" + id).header("Authorization", bearer(userId)));
    }
    private HttpRequest httpRequest(long userId) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path())).header("Authorization", bearer(userId)).GET().build();
    }
    private String error(ResultActions result, int status, String code) throws Exception {
        var response = result.andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.requestId").isString()).andExpect(jsonPath("$.fieldErrors").isArray())
                .andExpect(header().exists("X-Request-Id")).andReturn().getResponse();
        assertThat(json.readTree(response.getContentAsString()).size()).isEqualTo(4);
        return response.getContentAsString();
    }
}
