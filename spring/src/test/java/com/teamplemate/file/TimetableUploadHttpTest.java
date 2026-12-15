package com.teamplemate.file;

import static org.assertj.core.api.Assertions.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestConfig.class, TestObjectStorage.Config.class})
class TimetableUploadHttpTest {
    @LocalServerPort int port;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @Autowired TestObjectStorage storage;
    private long user;

    @BeforeEach
    void setup() {
        storage.reset(); user = users.signIn("http-upload-" + UUID.randomUUID(), "HTTP시험");
    }

    @Test
    void actualMultipartRequestCommitsAndReplaysWithoutDuplicatePut() throws Exception {
        byte[] png = TestImages.image("png");
        var request = multipart(png, "same-http");
        try (var http = HttpClient.newHttpClient()) {
            var first = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(first.statusCode()).isEqualTo(201);
            assertThat(json.readTree(first.body()).get("kind").asString()).isEqualTo("TIMETABLE");
            var second = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(second.statusCode()).isEqualTo(201);
            assertThat(json.readTree(second.body())).isEqualTo(json.readTree(first.body()));
            assertThat(first.headers().firstValue("Cache-Control")).contains("no-store");
        }
        assertThat(storage.puts.get()).isEqualTo(1); assertThat(count()).isEqualTo(1);
    }

    @Test
    void realMultipartParserReturnsCommon413BeforeAnyStorageWrite() throws Exception {
        byte[] tooLarge = Arrays.copyOf(TestImages.image("png"), 10 * 1024 * 1024 + 1);
        try (var http = HttpClient.newHttpClient()) {
            var result = http.send(multipart(tooLarge, "too-large"), HttpResponse.BodyHandlers.ofString());
            assertThat(result.statusCode()).isEqualTo(413);
            var body = json.readTree(result.body());
            assertThat(body.size()).isEqualTo(4);
            assertThat(body.get("code").asString()).isEqualTo("FILE_TOO_LARGE");
            assertThat(body.get("requestId").asString()).isEqualTo(result.headers().firstValue("X-Request-Id").orElseThrow());
        }
        assertThat(storage.puts.get()).isZero(); assertThat(count()).isZero();
    }

    @Test
    void malformedMultipartIsCommon400WithoutMetadata() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/files"))
                .header("Authorization", "Bearer " + tokens.issue(user).accessToken()).header("Idempotency-Key", "bad-body")
                .header("Content-Type", "multipart/form-data")
                .POST(HttpRequest.BodyPublishers.ofString("broken")).build();
        try (var http = HttpClient.newHttpClient()) {
            var result = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(result.statusCode()).isEqualTo(400);
            assertThat(json.readTree(result.body()).get("code").asString()).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(storage.puts.get()).isZero(); assertThat(count()).isZero();
    }

    private int count() { return jdbc.queryForObject("SELECT count(*) FROM files WHERE owner_user_id = ?", Integer.class, user); }
    private HttpRequest multipart(byte[] bytes, String key) throws Exception {
        String boundary = "test-" + UUID.randomUUID();
        byte[] body;
        try (var out = new ByteArrayOutputStream()) {
            out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"kind\"\r\n\r\nTIMETABLE\r\n"
                    + "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"timetable.png\"\r\n"
                    + "Content-Type: image/png\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(bytes); out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8)); body = out.toByteArray();
        }
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/files"))
                .header("Authorization", "Bearer " + tokens.issue(user).accessToken()).header("Idempotency-Key", key)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
    }
}
