package com.teamplemate.file;

import static org.assertj.core.api.Assertions.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.file.service.TimetableUploadService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.ContentDisposition;
import org.springframework.mock.web.MockMultipartFile;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestConfig.class, TestObjectStorage.Config.class})
class TimetableDownloadHttpTest {
    @LocalServerPort int port;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired TimetableUploadService uploads;
    @Autowired TestObjectStorage storage;
    @Autowired JsonMapper json;
    private long user;
    private long file;
    private byte[] bytes;

    @BeforeEach
    void setup() throws Exception {
        storage.reset();
        user = users.signIn("http-reader-" + UUID.randomUUID(), "다운시험");
        bytes = TestImages.image("png");
        file = Long.parseLong(uploads.upload(user, UUID.randomUUID().toString(), "TIMETABLE", null,
                new MockMultipartFile("file", "시간표 원본.png", "image/png", bytes)).body().id());
    }

    @Test
    void actualHttpDownloadReturnsAttachmentBytesAndClosesResource() throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            var result = http.send(request(user, "GET"), HttpResponse.BodyHandlers.ofByteArray());
            assertThat(result.statusCode()).isEqualTo(200);
            assertThat(result.body()).isEqualTo(bytes);
            assertThat(result.headers().firstValue("Content-Type")).contains("application/octet-stream");
            assertThat(result.headers().firstValue("Cache-Control")).contains("no-store");
            assertThat(result.headers().firstValue("Content-Length")).contains(Integer.toString(bytes.length));
            assertThat(ContentDisposition.parse(result.headers().firstValue("Content-Disposition").orElseThrow()).getFilename())
                    .isEqualTo("시간표 원본.png");
            for (String key : storage.objects.keySet()) assertThat(result.headers().toString()).doesNotContain(key);
        }
        assertThat(storage.opens.get()).isEqualTo(1); assertThat(storage.closes.get()).isEqualTo(1);
    }

    @Test
    void foreignUserAndRemoteFailureReturnCommonJsonBeforeBody() throws Exception {
        long other = users.signIn("http-other-" + UUID.randomUUID(), "다른사람");
        try (var http = HttpClient.newHttpClient()) {
            var foreign = http.send(request(other, "GET"), HttpResponse.BodyHandlers.ofString());
            assertThat(foreign.statusCode()).isEqualTo(404);
            assertThat(json.readTree(foreign.body()).get("code").asString()).isEqualTo("RESOURCE_NOT_FOUND");
            assertThat(storage.opens.get()).isZero();
            storage.beforeOpen = () -> { throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE); };
            var failure = http.send(request(user, "GET"), HttpResponse.BodyHandlers.ofString());
            assertThat(failure.statusCode()).isEqualTo(503);
            assertThat(json.readTree(failure.body()).get("code").asString()).isEqualTo("DEPENDENCY_UNAVAILABLE");
            assertThat(failure.headers().firstValue("Content-Disposition")).isEmpty();
        }
    }

    @Test
    void headReturnsNoBodyAndDoesNotOpenStorage() throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            var result = http.send(request(user, "HEAD"), HttpResponse.BodyHandlers.ofByteArray());
            assertThat(result.statusCode()).isEqualTo(200);
            assertThat(result.body()).isEmpty();
            assertThat(result.headers().firstValue("Content-Length")).contains(Integer.toString(bytes.length));
        }
        assertThat(storage.opens.get()).isZero();
    }

    private HttpRequest request(long user, String method) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/files/" + file + "/content"))
                .header("Authorization", "Bearer " + tokens.issue(user).accessToken())
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
    }
}
