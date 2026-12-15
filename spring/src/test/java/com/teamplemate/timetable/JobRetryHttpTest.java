package com.teamplemate.timetable;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.timetable.service.TimetableWorker;
import com.teamplemate.user.service.UserService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "teamplemate.timetable.auto-start=false")
@Import({PostgresTestConfig.class, TimetableTestConfig.class})
class JobRetryHttpTest {
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired TimetableWorker worker;
    @Autowired TimetableTestConfig.Storage storage;
    @Autowired TimetableTestConfig.Parser parser;
    @Autowired JsonMapper json;

    @BeforeEach void setup() { storage.reset(); parser.reset(); }

    @Test
    void failedJobCanBeRetriedOnceThenProcessedWithoutDuplicateResult() throws Exception {
        long user = user(); long other = user();
        long timetable = timetable(user);
        long failed = job(user, timetable, "FAILED");
        String path = "/api/v1/jobs/" + failed + "/retries";
        String key = UUID.randomUUID().toString();
        try (var http = HttpClient.newHttpClient()) {
            assertThat(post(http, path, other, key).statusCode()).isEqualTo(404);
            assertThat(post(http, path, user, null).statusCode()).isEqualTo(400);
            var accepted = post(http, path, user, key);
            assertThat(accepted.statusCode()).isEqualTo(202);
            var body = json.readTree(accepted.body());
            assertThat(body.size()).isEqualTo(3);
            assertThat(body.get("status").asString()).isEqualTo("QUEUED");
            assertThat(body.get("pollAfterMs").asInt()).isEqualTo(2000);
            long retry = Long.parseLong(body.get("jobId").asString());
            assertThat(retry).isNotEqualTo(failed);
            assertThat(post(http, path, user, key).body()).isEqualTo(accepted.body());
            assertThat(post(http, path, user, UUID.randomUUID().toString()).statusCode()).isEqualTo(409);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM jobs WHERE resource_id = ?", Integer.class, timetable)).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT status FROM jobs WHERE id = ?", String.class, failed)).isEqualTo("FAILED");
            worker.execute(retry);
            await().atMost(Duration.ofSeconds(8)).untilAsserted(() ->
                    assertThat(jdbc.queryForObject("SELECT status FROM jobs WHERE id = ?", String.class, retry))
                            .isEqualTo("SUCCEEDED"));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM schedule_events WHERE timetable_id = ?", Integer.class,
                    timetable)).isEqualTo(1);
            assertThat(post(http, path, user, UUID.randomUUID().toString()).statusCode()).isEqualTo(409);
        }
    }

    @Test
    void onlyFailedDraftAndValidRequestCanStartRetry() throws Exception {
        long user = user(); long timetable = timetable(user);
        long queued = job(user, timetable, "QUEUED");
        long failed = job(user, timetable, "FAILED");
        try (var http = HttpClient.newHttpClient()) {
            assertThat(post(http, "/api/v1/jobs/" + queued + "/retries", user, UUID.randomUUID().toString()).statusCode()).isEqualTo(409);
            assertThat(post(http, "/api/v1/jobs/" + failed + "/retries", user, UUID.randomUUID().toString()).statusCode()).isEqualTo(409);
            assertThat(post(http, "/api/v1/jobs/abc/retries", user, UUID.randomUUID().toString()).statusCode()).isEqualTo(400);
            assertThat(post(http, "/api/v1/jobs/999999999/retries", user, UUID.randomUUID().toString()).statusCode()).isEqualTo(404);
            jdbc.update("UPDATE jobs SET status = 'FAILED' WHERE id = ?", queued);
            jdbc.update("UPDATE timetables SET state = 'CONFIRMED' WHERE id = ?", timetable);
            assertThat(post(http, "/api/v1/jobs/" + failed + "/retries", user, UUID.randomUUID().toString()).statusCode()).isEqualTo(409);
        }
    }

    @Test
    void twoKeysCannotQueueTwoRetriesAtOnce() throws Exception {
        long user = user(); long timetable = timetable(user); long failed = job(user, timetable, "FAILED");
        String path = "/api/v1/jobs/" + failed + "/retries";
        try (var http = HttpClient.newHttpClient(); var pool = Executors.newFixedThreadPool(2)) {
            var gate = new CountDownLatch(1);
            var first = pool.submit(() -> { gate.await(); return post(http, path, user, UUID.randomUUID().toString()).statusCode(); });
            var second = pool.submit(() -> { gate.await(); return post(http, path, user, UUID.randomUUID().toString()).statusCode(); });
            gate.countDown();
            assertThat(java.util.List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(202, 409);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM jobs WHERE resource_id = ?", Integer.class,
                timetable)).isEqualTo(2);
    }

    private long user() { return users.signIn("retry-" + UUID.randomUUID(), "시험사용자"); }
    private long timetable(long user) {
        String key = "retry-source-" + UUID.randomUUID();
        storage.put(key, "image/png", new byte[]{1, 2, 3});
        long file = jdbc.queryForObject("""
                INSERT INTO files(owner_user_id,kind,storage_key,original_name,mime_type,size_bytes,state,
                  created_at,updated_at) VALUES (?, 'TIMETABLE', ?, '시간표.png', 'image/png', 3,
                  'UPLOADED', now(), now()) RETURNING id
                """, Long.class, user, key);
        return jdbc.queryForObject("""
                INSERT INTO timetables(user_id,source_file_id,version,state,created_at,updated_at)
                VALUES (?, ?, 1, 'DRAFT', now(), now()) RETURNING id
                """, Long.class, user, file);
    }
    private long job(long user, long resource, String status) {
        return jdbc.queryForObject("""
                INSERT INTO jobs(owner_user_id,kind,resource_id,status,error_code,created_at,updated_at)
                VALUES (?, 'TIMETABLE_PARSE', ?, ?, 'EXTRACTION_FAILED', now(), now()) RETURNING id
                """, Long.class, user, resource, status);
    }
    private HttpResponse<String> post(HttpClient http, String path, long user, String key) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + tokens.issue(user).accessToken());
        if (key != null) builder.header("Idempotency-Key", key);
        return http.send(builder.POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }
}
