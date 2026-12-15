package com.teamplemate.timetable;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.file.service.TimetableUploadService;
import com.teamplemate.job.service.TimetableJobService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.timetable.dto.FileInput;
import com.teamplemate.timetable.port.ParseFailure;
import com.teamplemate.timetable.port.TimetableParsePort.Event;
import com.teamplemate.timetable.service.*;
import com.teamplemate.user.service.UserService;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = "teamplemate.timetable.auto-start=false")
@AutoConfigureMockMvc
@Import({PostgresTestConfig.class, TimetableTestConfig.class})
class TimetableStartApiTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired TimetableUploadService uploads;
    @Autowired TimetableStartService start;
    @Autowired TimetableWorker worker;
    @Autowired TimetableWorkService work;
    @Autowired TimetableTestConfig.Storage storage;
    @Autowired TimetableTestConfig.Parser ai;
    @MockitoSpyBean TimetableJobService jobs;
    private long user;
    private long other;
    private String file;
    private static final String PATH = "/api/v1/users/me/timetables";

    @BeforeEach
    void setup() throws Exception {
        storage.reset(); ai.reset();
        user = users.signIn("parse-user-" + UUID.randomUUID(), "인식시험");
        other = users.signIn("parse-other-" + UUID.randomUUID(), "다른사람");
        file = upload(user);
    }

    @Test
    void acceptedCreatesDraftAndPrivateJobAtomicallyAndCanBePolled() throws Exception {
        var response = submit(user, UUID.randomUUID().toString(), body(file)).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("QUEUED")).andExpect(jsonPath("$.pollAfterMs").value(2000))
                .andReturn().getResponse();
        var accepted = json.readTree(response.getContentAsString());
        assertThat(accepted.size()).isEqualTo(3); assertThat(accepted.get("jobId").isString()).isTrue();
        String id = accepted.get("jobId").asString();
        mvc.perform(get("/api/v1/jobs/" + id).header("Authorization", bearer(user))).andExpect(status().isOk())
                .andExpect(jsonPath("$.resourceType").value("TIMETABLE")).andExpect(jsonPath("$.manualEntryAvailable").value(false));
        var draft = jdbc.queryForMap("SELECT * FROM timetables WHERE user_id = ?", user);
        assertThat(draft.get("state")).isEqualTo("DRAFT"); assertThat(draft.get("version")).isEqualTo(1);
        assertThat(draft.get("source_file_id")).isEqualTo(Long.parseLong(file));
        assertThat(draft.get("confirmed_at")).isNull();
        assertThat(ai.calls.get()).isZero(); assertThat(storage.reads.get()).isZero();
    }

    @Test
    void idempotentReplayReturnsSameResponseWithoutNewDraftJobOrEvent() throws Exception {
        String key = UUID.randomUUID().toString();
        String first = submit(user, key, body(file)).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        String second = submit(user, key, body(file)).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        assertThat(second).isEqualTo(first); assertThat(count("timetables")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM jobs WHERE owner_user_id = ?", Integer.class, user)).isEqualTo(1);
        String anotherFile = upload(user);
        error(submit(user, key, body(anotherFile)), 409, "IDEMPOTENCY_KEY_REUSED");
        assertThat(count("timetables")).isEqualTo(1);
    }

    @Test
    void validatesCurrentOwnershipAndAccountEvenForCachedReplay() throws Exception {
        String key = UUID.randomUUID().toString(); start.start(user, key, new FileInput(file));
        jdbc.update("UPDATE files SET retention_until = now() - interval '1 second' WHERE id = ?", Long.parseLong(file));
        error(submit(user, key, body(file)), 404, "RESOURCE_NOT_FOUND");
        jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", user);
        error(submit(user, key, body(file)), 401, "UNAUTHENTICATED");
    }

    @Test
    void foreignMissingAndNonTimetableFilesArePrivate() throws Exception {
        error(submit(other, UUID.randomUUID().toString(), body(file)), 404, "RESOURCE_NOT_FOUND");
        error(submit(user, UUID.randomUUID().toString(), body("9223372036854775807")), 404, "RESOURCE_NOT_FOUND");
        error(mvc.perform(post(PATH).header("Authorization", bearer(other)).header("X-User-Id", user)
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType("application/json").content(body(file))), 404, "RESOURCE_NOT_FOUND");
        assertThat(count("timetables")).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"fileId\":1}", "{}", "null", "[]", "{\"fileId\":null}",
            "{\"fileId\":\"1\",\"userId\":\"1\"}", "{\"fileId\":\"1\",\"fileId\":\"2\"}",
            "{\"fileId\":true}", "{\"fileId\":\"01\"}", "{\"fileId\":\"0\"}", "{\"fileId\":\"-1\"}",
            "{\"fileId\":\"1.0\"}", "{\"fileId\":\"9223372036854775808\"}", "{\"fileId\":\" 1\"}", "{"})
    void rejectsInvalidOrExtraInputWithoutRows(String input) throws Exception {
        error(submit(user, UUID.randomUUID().toString(), input), 400, "VALIDATION_ERROR");
        assertThat(count("timetables")).isZero();
    }

    @Test
    void requiresAuthenticationAndIdempotencyKey() throws Exception {
        error(mvc.perform(post(PATH).contentType("application/json").content(body(file))), 401, "UNAUTHENTICATED");
        error(mvc.perform(post(PATH).header("Authorization", bearer(user)).contentType("application/json").content(body(file))), 400, "VALIDATION_ERROR");
        error(submit(user, " ", body(file)), 400, "VALIDATION_ERROR");
        error(submit(Long.MAX_VALUE, "key", body(file)), 401, "UNAUTHENTICATED");
        assertThat(count("timetables")).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"REJECTED", "EXPIRED"})
    void unavailableFilesCannotCreateJobs(String state) throws Exception {
        if (state.equals("EXPIRED")) jdbc.update("UPDATE files SET retention_until = now() WHERE id = ?", Long.parseLong(file));
        else jdbc.update("UPDATE files SET state = ? WHERE id = ?", state, Long.parseLong(file));
        error(submit(user, UUID.randomUUID().toString(), body(file)), 404, "RESOURCE_NOT_FOUND");
        assertThat(count("timetables")).isZero();
    }

    @Test
    void jobCreationFailureRollsBackDraftAndIdempotencyResponse() throws Exception {
        String key = UUID.randomUUID().toString();
        doThrow(new IllegalStateException("private DB detail")).when(jobs).queue(eq(user), anyLong());
        String result = error(submit(user, key, body(file)), 500, "INTERNAL_ERROR");
        assertThat(result).doesNotContain("private DB detail"); assertThat(count("timetables")).isZero();
        reset(jobs);
        submit(user, key, body(file)).andExpect(status().isAccepted());
        assertThat(count("timetables")).isEqualTo(1);
    }

    @Test
    void concurrentDifferentKeysAllocateDistinctSequentialVersions() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            var gate = new CountDownLatch(1);
            Callable<String> operation = () -> { gate.await(); return start.start(user, UUID.randomUUID().toString(), new FileInput(file)).body().jobId(); };
            var a = pool.submit(operation); var b = pool.submit(operation); gate.countDown();
            assertThat(a.get(5, TimeUnit.SECONDS)).isNotEqualTo(b.get(5, TimeUnit.SECONDS));
        }
        assertThat(jdbc.queryForList("SELECT version FROM timetables WHERE user_id = ? ORDER BY version", Integer.class, user)).containsExactly(1, 2);
    }

    @Test
    void concurrentSameKeyCreatesOnlyOneJob() throws Exception {
        String key = UUID.randomUUID().toString();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var gate = new CountDownLatch(1);
            Callable<String> operation = () -> {
                gate.await();
                try { return start.start(user, key, new FileInput(file)).body().jobId(); }
                catch (com.teamplemate.shared.error.ApiException ex) {
                    assertThat(ex.code().name()).isEqualTo("REQUEST_IN_PROGRESS"); return "in-progress";
                }
            };
            var a = pool.submit(operation); var b = pool.submit(operation); gate.countDown();
            var results = List.of(a.get(5, TimeUnit.SECONDS), b.get(5, TimeUnit.SECONDS));
            String replay = start.start(user, key, new FileInput(file)).body().jobId();
            assertThat(results).allMatch(value -> value.equals(replay) || value.equals("in-progress"));
        }
        assertThat(count("timetables")).isEqualTo(1);
    }

    @Test
    void workerStoresValidatedDraftAndSucceedsWithoutHoldingDatabaseTransactionOverIo() throws Exception {
        long id = queue(); worker.execute(id); terminal(id, "SUCCEEDED");
        assertThat(ai.calls.get()).isEqualTo(1); assertThat(storage.reads.get()).isEqualTo(1); assertThat(storage.closes.get()).isEqualTo(1);
        assertThat(ai.transaction).isFalse(); assertThat(storage.transaction).isFalse(); assertThat(ai.thread).startsWith("timetable-");
        var row = jdbc.queryForMap("SELECT * FROM timetables WHERE user_id = ?", user);
        assertThat(row.get("state")).isEqualTo("DRAFT"); assertThat(row.get("confirmed_at")).isNull();
        assertThat(json.readTree(row.get("parsed_result").toString()).get("events").get(0).get("title").asString()).isEqualTo("알고리즘");
        assertThat(jdbc.queryForObject("SELECT finished_at IS NOT NULL AND started_at IS NOT NULL FROM jobs WHERE id = ?", Boolean.class, id)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"EXTRACTION_FAILED", "NO_VALID_CONTENT", "DEPENDENCY_UNAVAILABLE"})
    void aiFailureKeepsDraftAndManualEntryPath(String code) throws Exception {
        ai.failure = new ParseFailure(ParseFailure.Code.valueOf(code));
        long id = queue(); worker.execute(id); terminal(id, "FAILED");
        mvc.perform(get("/api/v1/jobs/" + id).header("Authorization", bearer(user)))
                .andExpect(jsonPath("$.errorCode").value(code)).andExpect(jsonPath("$.manualEntryAvailable").value(true))
                .andExpect(jsonPath("$.resourceId").isString());
        assertEmptyDraft();
    }

    @Test
    void storageFailureDoesNotCallAiAndKeepsDraft() throws Exception {
        storage.beforeRead = () -> { throw new IllegalStateException("secret bucket"); };
        long id = queue(); worker.execute(id); terminal(id, "FAILED");
        assertThat(ai.calls.get()).isZero(); assertThat(code(id)).isEqualTo("DEPENDENCY_UNAVAILABLE"); assertEmptyDraft();
    }

    @Test
    void storageSizeMismatchClosesStreamAndDoesNotCallAi() throws Exception {
        storage.lengthOverride = 999;
        long id = queue(); worker.execute(id); terminal(id, "FAILED");
        assertThat(ai.calls.get()).isZero(); assertThat(storage.closes.get()).isEqualTo(1);
        assertThat(code(id)).isEqualTo("DEPENDENCY_UNAVAILABLE");
    }

    @Test
    void duplicateWorkersAndTerminalReplayDoNotRepeatAi() throws Exception {
        ai.gate = new CountDownLatch(1);
        long id = queue(); worker.execute(id); assertThat(ai.entered.await(5, TimeUnit.SECONDS)).isTrue();
        worker.execute(id); ai.gate.countDown(); terminal(id, "SUCCEEDED"); worker.execute(id);
        await().during(Duration.ofMillis(150)).atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(ai.calls.get()).isEqualTo(1));
    }

    @Test
    void rejectedDispatchMarksFailedAndLeavesManualEntry() {
        long id = queue();
        var rejected = mock(TimetableWorker.class);
        doThrow(new TaskRejectedException("private thread detail")).when(rejected).execute(id);
        new TimetableQueuedListener(rejected, jobs).onQueued(new TimetableQueued(id));
        assertThat(code(id)).isEqualTo("DEPENDENCY_UNAVAILABLE"); assertEmptyDraft();
    }

    @Test
    void invalidOutputAndEmptyOutputDoNotBecomeSuccessfulJobs() {
        ai.events = List.of(new Event("잘못된 시각", 1, "10:00", "09:00", null));
        long id = queue(); worker.execute(id); terminal(id, "FAILED"); assertThat(code(id)).isEqualTo("EXTRACTION_FAILED");
        ai.events = List.of();
        long empty = queue(); worker.execute(empty); terminal(empty, "FAILED"); assertThat(code(empty)).isEqualTo("NO_VALID_CONTENT");
    }

    @Test
    void withdrawingWhileAiRunsPreventsSavingItsResult() throws Exception {
        ai.gate = new CountDownLatch(1);
        long id = queue(); worker.execute(id); assertThat(ai.entered.await(5, TimeUnit.SECONDS)).isTrue();
        jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", user);
        ai.gate.countDown(); terminal(id, "FAILED"); assertEmptyDraft();
    }

    @Test
    void completionFailureRollsBackParsedDraftAndMarksJobFailed() {
        doThrow(new IllegalStateException("private commit detail")).when(jobs).succeed(anyLong());
        long id = queue(); worker.execute(id); terminal(id, "FAILED");
        assertThat(code(id)).isEqualTo("INTERNAL_ERROR"); assertEmptyDraft();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM schedule_events WHERE user_id = ?", Integer.class, user)).isZero();
    }

    private long queue() { return Long.parseLong(start.start(user, UUID.randomUUID().toString(), new FileInput(file)).body().jobId()); }
    private void terminal(long id, String expected) {
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> assertThat(jdbc.queryForObject("SELECT status FROM jobs WHERE id = ?", String.class, id)).isEqualTo(expected));
    }
    private String code(long id) { return jdbc.queryForObject("SELECT error_code FROM jobs WHERE id = ?", String.class, id); }
    private int count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE user_id = ?", Integer.class, user); }
    private void assertEmptyDraft() {
        for (String draft : jdbc.queryForList("SELECT parsed_result::text FROM timetables WHERE user_id = ?", String.class, user))
            assertThat(json.readTree(draft).get("events").size()).isZero();
    }
    private String upload(long owner) throws Exception {
        var bytes = new ByteArrayOutputStream(); ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", bytes);
        return uploads.upload(owner, UUID.randomUUID().toString(), "TIMETABLE", null,
                new MockMultipartFile("file", "개인 시간표.png", "image/png", bytes.toByteArray())).body().id();
    }
    private String bearer(long owner) { return "Bearer " + tokens.issue(owner).accessToken(); }
    private String body(String id) { return "{\"fileId\":\"" + id + "\"}"; }
    private ResultActions submit(long owner, String key, String body) throws Exception {
        return mvc.perform(post(PATH).header("Authorization", bearer(owner)).header("Idempotency-Key", key).contentType("application/json").content(body));
    }
    private String error(ResultActions result, int expected, String code) throws Exception {
        return result.andExpect(status().is(expected)).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.requestId").isString()).andExpect(jsonPath("$.fieldErrors").isArray())
                .andReturn().getResponse().getContentAsString();
    }
}
