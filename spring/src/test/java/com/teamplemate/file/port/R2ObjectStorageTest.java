package com.teamplemate.file.port;

import static org.assertj.core.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class R2ObjectStorageTest {
    private HttpServer server;
    private R2ObjectStorage storage;
    private final LinkedBlockingQueue<Request> requests = new LinkedBlockingQueue<>();
    private final byte[] download = new byte[]{7, 8, 9};
    private final AtomicInteger responseStatus = new AtomicInteger(200);
    private final R2Properties properties = new R2Properties("0".repeat(32), "test-access", "test-secret-not-real", "private-test");

    @BeforeEach
    void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                    Map.copyOf(exchange.getRequestHeaders()), exchange.getRequestBody().readAllBytes()));
            int code = responseStatus.get();
            if (code == 403) {
                byte[] body = "<Error><Code>AccessDenied</Code><Message>private provider detail</Message></Error>".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/xml");
                exchange.sendResponseHeaders(code, body.length); exchange.getResponseBody().write(body);
            } else if (exchange.getRequestMethod().equals("GET") && code == 200) {
                exchange.getResponseHeaders().add("Content-Type", "image/png");
                exchange.sendResponseHeaders(200, download.length);
                exchange.getResponseBody().write(download);
            } else exchange.sendResponseHeaders(exchange.getRequestMethod().equals("DELETE") ? 204 : code, -1);
            exchange.close();
        });
        server.start();
        var client = R2ObjectStorage.buildClient(properties, URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
        storage = new R2ObjectStorage(properties, client);
    }

    @AfterEach
    void cleanup() { storage.close(); server.stop(0); }

    @Test
    void putUsesSignedPathStyleBoundedPayloadWithoutChunkedOrOptionalChecksum() {
        byte[] bytes = {1, 2, 3, 4};
        storage.put("timetables/test-object", "image/png", bytes);
        Request request = requests.remove();
        assertThat(request.method()).isEqualTo("PUT");
        assertThat(request.path()).isEqualTo("/private-test/timetables/test-object");
        assertThat(request.body()).isEqualTo(bytes);
        assertThat(request.header("Authorization")).startsWith("AWS4-HMAC-SHA256 ").contains("Credential=test-access/", "/auto/s3/aws4_request");
        assertThat(request.header("Content-Type")).isEqualTo("image/png");
        assertThat(request.header("Content-Length")).isEqualTo("4");
        assertThat(request.header("Content-Encoding")).doesNotContain("aws-chunked");
        assertThat(request.header("Transfer-Encoding")).isEmpty();
        assertThat(request.header("x-amz-sdk-checksum-algorithm")).isEmpty();
        assertThat(request.header("x-amz-checksum-crc32")).isEmpty();
        assertThat(request.header("Cache-Control")).isEqualTo("private, no-store");
    }

    @Test
    void compensationDeletesOnlySpecifiedObjectWithSignature() {
        storage.delete("timetables/failed-object");
        Request request = requests.remove();
        assertThat(request.method()).isEqualTo("DELETE");
        assertThat(request.path()).isEqualTo("/private-test/timetables/failed-object");
        assertThat(request.header("Authorization")).startsWith("AWS4-HMAC-SHA256 ");
    }

    @Test
    void remoteErrorsAreMaskedAndNotRetried() {
        responseStatus.set(403);
        assertThatThrownBy(() -> storage.put("private-key", "image/png", new byte[]{1}))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE);
                    assertThat(ex.getMessage()).doesNotContain("private-key", "private provider detail", properties.secretAccessKey());
                    assertThat(ex.getCause()).isNull();
                });
        assertThat(requests).hasSize(1);
        assertThatThrownBy(() -> storage.delete("private-key")).isInstanceOfSatisfying(ApiException.class,
                ex -> assertThat(ex.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
        assertThat(requests).hasSize(2);
    }

    @Test
    void getUsesSignedRequestAndReturnsStreamAndConfirmedLength() throws Exception {
        try (var object = storage.open("timetables/original")) {
            assertThat(object.sizeBytes()).isEqualTo(download.length);
            assertThat(object.stream().readAllBytes()).isEqualTo(download);
            assertThat(object.toString()).doesNotContain("original", "private-test");
        }
        Request request = requests.remove();
        assertThat(request.method()).isEqualTo("GET");
        assertThat(request.path()).isEqualTo("/private-test/timetables/original");
        assertThat(request.header("Authorization")).startsWith("AWS4-HMAC-SHA256 ").contains("/auto/s3/aws4_request");
    }

    @Test
    void missingRemoteObjectIsGeneric503() {
        responseStatus.set(404);
        assertThatThrownBy(() -> storage.open("private-missing-key"))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE);
                    assertThat(ex.getMessage()).doesNotContain("private-missing-key", "private-test");
                    assertThat(ex.getCause()).isNull();
                });
        assertThat(requests).hasSize(1);
    }

    @Test
    void absentConfigurationFailsClosedAndConfigStringIsRedacted() {
        var missing = new R2ObjectStorage(new R2Properties("", "", "", ""));
        assertThatThrownBy(missing::requireConfigured).isInstanceOfSatisfying(ApiException.class,
                ex -> assertThat(ex.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
        assertThat(requests).isEmpty();
        assertThat(properties.toString()).doesNotContain(properties.accountId(), properties.accessKeyId(), properties.secretAccessKey(), properties.bucket());
    }

    private record Request(String method, String path, Map<String, java.util.List<String>> headers, byte[] body) {
        String header(String name) {
            return headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(name))
                    .map(e -> e.getValue().getFirst()).findFirst().orElse("");
        }
    }
}
