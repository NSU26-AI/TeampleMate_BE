package com.teamplemate.timetable;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

import com.sun.net.httpserver.HttpServer;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.file.port.ObjectStoragePort;
import com.teamplemate.file.service.TimetableUploadService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "teamplemate.timetable.auto-start=true")
@Import({PostgresTestConfig.class, TimetableParseHttpTest.StorageConfig.class})
@ExtendWith(OutputCaptureExtension.class)
class TimetableParseHttpTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String EVENT = "{\"title\":\"알고리즘\",\"dayOfWeek\":1,\"startTime\":\"09:00\",\"endTime\":\"10:00\",\"location\":null}";
    private static final String VALID = reply(EVENT);
    private static final AtomicInteger calls = new AtomicInteger();
    private static volatile String responseBody = VALID;
    private static volatile int responseStatus = 200;
    private static volatile String requestBody;
    private static volatile String authorization;
    private static volatile CountDownLatch gate;
    private static final HttpServer SERVER = server();
    @LocalServerPort int port;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired TimetableUploadService uploads;
    @Autowired TimetableTestConfig.Storage storage;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.teamplemate.timetable.service.TimetableStartService start;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    private long user;
    private String file;
    private byte[] image;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("teamplemate.ai.base-url", () -> "http://127.0.0.1:" + SERVER.getAddress().getPort());
        registry.add("teamplemate.ai.service-token", () -> "timetable-test-service-token");
    }
    @BeforeEach
    void setup() throws Exception {
        calls.set(0); responseBody = VALID; responseStatus = 200; requestBody = null; authorization = null; gate = null;
        storage.reset(); user = users.signIn("http-parse-" + UUID.randomUUID(), "인식전송");
        var bytes = new ByteArrayOutputStream(); ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", bytes);
        image = bytes.toByteArray();
        file = uploads.upload(user, UUID.randomUUID().toString(), "TIMETABLE", null,
                new MockMultipartFile("file", "개인 시간표.png", "image/png", image)).body().id();
    }
    @AfterAll static void close() { SERVER.stop(0); }

    @Test
    void actualHttpReturnsBeforeAiFinishesAndReplayRunsAiOnlyOnce(CapturedOutput output) throws Exception {
        gate = new CountDownLatch(1);
        String key = UUID.randomUUID().toString();
        try (var http = HttpClient.newHttpClient()) {
            var first = http.send(request(key, "{\"fileId\":\"" + file + "\"}"), HttpResponse.BodyHandlers.ofString());
            assertThat(first.statusCode()).isEqualTo(202);
            assertThat(first.headers().firstValue("Cache-Control")).contains("no-store");
            var accepted = JSON.readTree(first.body()); assertThat(accepted.size()).isEqualTo(3);
            long job = Long.parseLong(accepted.get("jobId").asString());
            await().atMost(Duration.ofSeconds(4)).untilAsserted(() -> assertThat(calls.get()).isEqualTo(1));
            assertThat(jdbc.queryForObject("SELECT status FROM jobs WHERE id = ?", String.class, job)).isEqualTo("RUNNING");
            var replay = http.send(request(key, "{\"fileId\":\"" + file + "\"}"), HttpResponse.BodyHandlers.ofString());
            assertThat(replay.statusCode()).isEqualTo(202); assertThat(replay.body()).isEqualTo(first.body());
            gate.countDown(); terminal(job, "SUCCEEDED");
            var poll = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/jobs/" + job))
                    .header("Authorization", "Bearer " + tokens.issue(user).accessToken()).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(poll.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(poll.body()).get("resourceType").asString()).isEqualTo("TIMETABLE");
            String timetableId = JSON.readTree(poll.body()).get("resourceId").asString();
            var draft = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/users/me/timetables/" + timetableId))
                    .header("Authorization", "Bearer " + tokens.issue(user).accessToken()).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(draft.statusCode()).isEqualTo(200);
            var snapshot = JSON.readTree(draft.body());
            assertThat(snapshot.get("state").asString()).isEqualTo("DRAFT");
            assertThat(snapshot.get("events").get(0).get("id").isString()).isTrue();
            assertThat(snapshot.get("events").get(0).get("title").asString()).isEqualTo("알고리즘");
            assertThat(snapshot.get("events").get(0).get("timezone").asString()).isEqualTo("Asia/Seoul");
            assertThat(calls.get()).isEqualTo(1); assertThat(storage.reads.get()).isEqualTo(1); assertThat(storage.closes.get()).isEqualTo(1);
            assertThat(authorization).isEqualTo("Bearer timetable-test-service-token");
            var sent = JSON.readTree(requestBody); assertThat(sent.size()).isEqualTo(2);
            assertThat(sent.get("mimeType").asString()).isEqualTo("image/png");
            assertThat(Base64.getDecoder().decode(sent.get("imageBase64").asString())).isEqualTo(image);
            assertThat(jdbc.queryForObject("SELECT state FROM timetables WHERE user_id = ?", String.class, user)).isEqualTo("DRAFT");
            assertThat(output.getAll()).doesNotContain("timetable-test-service-token", sent.get("imageBase64").asString());
        } finally { gate.countDown(); }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void actualHttpConfirmsRecognizedOrManuallyEnteredClasses(boolean failedRecognition) throws Exception {
        if (failedRecognition) responseStatus = 503;
        try (var http = HttpClient.newHttpClient()) {
            var accepted = http.send(request(UUID.randomUUID().toString(), "{\"fileId\":\"" + file + "\"}"),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(accepted.statusCode()).isEqualTo(202);
            long job = Long.parseLong(JSON.readTree(accepted.body()).get("jobId").asString());
            terminal(job, failedRecognition ? "FAILED" : "SUCCEEDED");
            var poll = http.send(getRequest("/api/v1/jobs/" + job), HttpResponse.BodyHandlers.ofString());
            assertThat(poll.statusCode()).isEqualTo(200);
            var jobBody = JSON.readTree(poll.body());
            assertThat(jobBody.get("manualEntryAvailable").booleanValue()).isEqualTo(failedRecognition);
            String id = jobBody.get("resourceId").asString();
            String path = "/api/v1/users/me/timetables/" + id;
            var draft = http.send(getRequest(path), HttpResponse.BodyHandlers.ofString());
            assertThat(draft.statusCode()).isEqualTo(200);
            var snapshot = JSON.readTree(draft.body());
            assertThat(snapshot.get("state").asString()).isEqualTo("DRAFT");
            assertThat(snapshot.get("events").size()).isEqualTo(failedRecognition ? 0 : 1);
            int version = snapshot.get("version").intValue();
            String input = """
                    {"version":%d,"events":[{"kind":"CLASS","title":"수정한 수업","recurrence":"WEEKLY",
                    "dayOfWeek":2,"startTime":"13:00","endTime":"14:30","validFrom":"2026-09-01",
                    "validUntil":"2026-12-31","timezone":"Asia/Seoul"}]}
                    """.formatted(version);
            String key = UUID.randomUUID().toString();
            var confirm = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path + "/confirmation"))
                    .timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer " + tokens.issue(user).accessToken())
                    .header("Idempotency-Key", key).header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(input)).build();
            var confirmed = http.send(confirm, HttpResponse.BodyHandlers.ofString());
            assertThat(confirmed.statusCode()).isEqualTo(200);
            var confirmedBody = JSON.readTree(confirmed.body());
            assertThat(confirmedBody.get("state").asString()).isEqualTo("CONFIRMED");
            assertThat(confirmedBody.get("events").get(0).get("title").asString()).isEqualTo("수정한 수업");
            assertThat(http.send(confirm, HttpResponse.BodyHandlers.ofString()).body()).isEqualTo(confirmed.body());
            var current = http.send(getRequest("/api/v1/users/me/timetables/current"), HttpResponse.BodyHandlers.ofString());
            assertThat(current.statusCode()).isEqualTo(200);
            assertThat(current.body()).isEqualTo(confirmed.body());
        }
    }

    private HttpRequest getRequest(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + tokens.issue(user).accessToken()).GET().build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"bad-time", "overlap", "fractional-day", "long-title", "empty", "malformed", "too-large",
            "provider-503", "unknown-422", "extraction-422", "empty-422", "wrong-202", "missing-field"})
    void invalidAiResponsesLeaveFailedJobAndManualDraftWithoutLeakingProviderText(String mode, CapturedOutput output) throws Exception {
        String expected = "EXTRACTION_FAILED";
        switch (mode) {
            case "bad-time" -> responseBody = VALID.replace("09:00", "25:00");
            case "overlap" -> responseBody = reply(EVENT + "," + EVENT.replace("알고리즘", "다른 수업"));
            case "fractional-day" -> responseBody = VALID.replace("\"dayOfWeek\":1", "\"dayOfWeek\":1.5");
            case "long-title" -> responseBody = VALID.replace("알고리즘", "가".repeat(201));
            case "empty" -> { responseBody = reply(""); expected = "NO_VALID_CONTENT"; }
            case "malformed" -> { responseBody = "{"; expected = "DEPENDENCY_UNAVAILABLE"; }
            case "too-large" -> responseBody = " ".repeat(256 * 1024 + 1);
            case "provider-503" -> { responseStatus = 503; responseBody = "private-provider-secret"; expected = "DEPENDENCY_UNAVAILABLE"; }
            case "unknown-422" -> { responseStatus = 422; responseBody = "{\"code\":\"private-provider-secret\"}"; expected = "DEPENDENCY_UNAVAILABLE"; }
            case "extraction-422" -> { responseStatus = 422; responseBody = "{\"code\":\"EXTRACTION_FAILED\"}"; }
            case "empty-422" -> { responseStatus = 422; responseBody = "{\"code\":\"NO_VALID_CONTENT\"}"; expected = "NO_VALID_CONTENT"; }
            case "wrong-202" -> { responseStatus = 202; expected = "DEPENDENCY_UNAVAILABLE"; }
            case "missing-field" -> responseBody = VALID.replace(",\"location\":null", "");
            default -> throw new IllegalArgumentException(mode);
        }
        try (var http = HttpClient.newHttpClient()) {
            var accepted = http.send(request(UUID.randomUUID().toString(), "{\"fileId\":\"" + file + "\"}"), HttpResponse.BodyHandlers.ofString());
            assertThat(accepted.statusCode()).isEqualTo(202);
            long id = Long.parseLong(JSON.readTree(accepted.body()).get("jobId").asString()); terminal(id, "FAILED");
            assertThat(jdbc.queryForObject("SELECT error_code FROM jobs WHERE id = ?", String.class, id)).isEqualTo(expected);
            assertThat(jdbc.queryForObject("SELECT resource_id IS NOT NULL FROM jobs WHERE id = ?", Boolean.class, id)).isTrue();
            var draft = JSON.readTree(jdbc.queryForObject("SELECT parsed_result::text FROM timetables WHERE user_id = ?", String.class, user));
            assertThat(draft.get("events").size()).isZero();
            assertThat(output.getAll()).doesNotContain("private-provider-secret");
        }
    }

    @Test
    void rejectsNumericFileIdOverRealHttpWithoutStartingAi() throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            var result = http.send(request(UUID.randomUUID().toString(), "{\"fileId\":" + file + "}"), HttpResponse.BodyHandlers.ofString());
            assertThat(result.statusCode()).isEqualTo(400); assertThat(JSON.readTree(result.body()).get("code").asString()).isEqualTo("VALIDATION_ERROR");
            assertThat(calls.get()).isZero();
        }
    }

    @Test
    void rollingBackAfterPublishingEventDoesNotDispatchWorkerOrPersistDraft() {
        String key = UUID.randomUUID().toString();
        var transaction = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        transaction.execute(status -> {
            start.start(user, key, new com.teamplemate.timetable.dto.FileInput(file));
            status.setRollbackOnly();
            return null;
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM timetables WHERE user_id = ?", Integer.class, user)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM jobs WHERE owner_user_id = ?", Integer.class, user)).isZero();
        await().during(Duration.ofMillis(150)).atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(calls.get()).isZero());
    }

    private HttpRequest request(String key, String body) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/users/me/timetables"))
                .timeout(Duration.ofSeconds(4)).header("Authorization", "Bearer " + tokens.issue(user).accessToken())
                .header("Idempotency-Key", key).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }
    private void terminal(long id, String state) {
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> assertThat(jdbc.queryForObject("SELECT status FROM jobs WHERE id = ?", String.class, id)).isEqualTo(state));
    }
    private static String reply(String events) { return "{\"events\":[" + events + "],\"modelId\":\"test-model\",\"promptVersion\":\"v1\"}"; }
    private static HttpServer server() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory()));
            server.createContext("/internal/v1/timetable-parses", exchange -> {
                try (exchange) {
                    requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    authorization = exchange.getRequestHeaders().getFirst("Authorization"); calls.incrementAndGet();
                    try { if (gate != null) gate.await(5, TimeUnit.SECONDS); }
                    catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                    byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(responseStatus, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            server.start(); return server;
        } catch (java.io.IOException ex) { throw new IllegalStateException(ex); }
    }
    @TestConfiguration(proxyBeanMethods = false)
    static class StorageConfig {
        @Bean @Primary TimetableTestConfig.Storage timetableStorage() { return new TimetableTestConfig.Storage(); }
    }
}
