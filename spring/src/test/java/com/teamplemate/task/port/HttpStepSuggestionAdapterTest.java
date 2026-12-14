/*
 * HttpStepSuggestionAdapter(POST /internal/v1/step-suggestions) 단위 테스트(이슈 #70).
 * 스프링 컨텍스트 없이 JDK HttpServer 스텁에 RestClient를 붙인다. 스텁은 받은 요청을 적고 정한 응답을 돌려준다.
 * 계약: 200이고 stepTexts가 온전하면 그 목록, 그 밖(200 아님, 읽을 수 없는 본문, 시간 초과, 연결 실패)은
 *       ApiException(DEPENDENCY_UNAVAILABLE). 로그와 예외에는 제목·설명·단계 문장이 남지 않는다.
 */
package com.teamplemate.task.port;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpServer;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

class HttpStepSuggestionAdapterTest {

    private static final String TITLE = "secret-title-1a2b";
    private static final String DESCRIPTION = "secret-description-3c4d";
    private static final String STEP = "secret-step-5e6f";

    private record Received(String method, String path, String body) {}

    private final List<Received> received = new ArrayList<>();
    private HttpServer stub;
    private volatile int status;
    private volatile String responseBody;
    private volatile long delayMillis;
    private ListAppender<ILoggingEvent> logs;
    private Level originalRootLevel;

    @BeforeEach
    void start() throws IOException {
        status = 200;
        responseBody = "{\"stepTexts\":[\"" + STEP + "\",\"b\"],\"modelId\":\"m\",\"promptVersion\":\"p\"}";
        delayMillis = 0;
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/", exchange -> {
            byte[] in = exchange.getRequestBody().readAllBytes();
            synchronized (received) {
                received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        new String(in, StandardCharsets.UTF_8)));
            }
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] out = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, out.length == 0 ? -1 : out.length);
            if (out.length > 0) {
                exchange.getResponseBody().write(out);
            }
            exchange.close();
        });
        stub.start();
        // 어떤 로거의 DEBUG 출력이든 잡도록 루트에 붙인다
        logs = new ListAppender<>();
        logs.start();
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        originalRootLevel = root.getLevel();
        root.setLevel(Level.DEBUG);
        root.addAppender(logs);
    }

    @AfterEach
    void stop() {
        stub.stop(0);
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        root.detachAppender(logs);
        // 뒤에 도는 테스트의 로그 단언이 DEBUG 로그에 깨지지 않게 되돌린다
        root.setLevel(originalRootLevel);
    }

    private static RestClient client(String baseUrl, Duration readTimeout) {
        HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2)).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(readTimeout);
        return RestClient.builder().requestFactory(factory).baseUrl(baseUrl).build();
    }

    private HttpStepSuggestionAdapter adapter(Duration readTimeout) {
        return new HttpStepSuggestionAdapter(
                client("http://127.0.0.1:" + stub.getAddress().getPort(), readTimeout));
    }

    private HttpStepSuggestionAdapter adapter() {
        return adapter(Duration.ofSeconds(3));
    }

    private void assertUnavailable(HttpStepSuggestionAdapter adapter) {
        assertThatThrownBy(() -> adapter.suggest(2L, TITLE, DESCRIPTION))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE);
                    // 원인 예외의 메시지에는 주고받은 본문이 들어 있을 수 있다
                    assertThat(e.getCause()).isNull();
                });
    }

    private void assertNoTextInLogs() {
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(m -> m.contains(TITLE) || m.contains(DESCRIPTION) || m.contains(STEP));
        assertThat(logs.list).extracting(ILoggingEvent::getThrowableProxy).containsOnlyNulls();
    }

    @Test
    @DisplayName("200이면 단계 목록을 돌려주고, 문자열 roomId와 제목·설명을 POST로 보낸다")
    void success() {
        assertThat(adapter().suggest(2L, TITLE, DESCRIPTION)).containsExactly(STEP, "b");

        assertThat(received).singleElement().satisfies(request -> {
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.path()).isEqualTo("/internal/v1/step-suggestions");
            Map<String, Object> body = JsonPath.read(request.body(), "$");
            assertThat(body).containsOnlyKeys("roomId", "title", "description")
                    .containsEntry("roomId", "2").containsEntry("title", TITLE)
                    .containsEntry("description", DESCRIPTION);
        });
        assertNoTextInLogs();
    }

    @Test
    @DisplayName("설명이 없으면 description을 null로 보내고 정상으로 받는다")
    void nullDescription() {
        // 설명은 선택 항목이다. AI 스키마는 null을 허용한다
        assertThat(adapter().suggest(2L, TITLE, null)).containsExactly(STEP, "b");

        assertThat(received).singleElement().satisfies(request -> {
            Map<String, Object> body = JsonPath.read(request.body(), "$");
            assertThat(body).containsOnlyKeys("roomId", "title", "description").containsEntry("description", null);
        });
    }

    @Test
    @DisplayName("202·422·503은 본문과 상관없이 DEPENDENCY_UNAVAILABLE")
    void nonOkStatusIsUnavailable() {
        for (int s : new int[] {202, 422, 503}) {
            status = s;

            assertUnavailable(adapter());
        }
        assertNoTextInLogs();
    }

    @Test
    @DisplayName("200이어도 깨진 JSON, stepTexts 누락, null 원소면 DEPENDENCY_UNAVAILABLE")
    void unreadableBodyIsUnavailable() {
        for (String body : new String[] {
                "", "{\"stepTexts\":[\"" + STEP + "\"", "{}", "{\"stepTexts\":null}",
                "{\"stepTexts\":[\"" + STEP + "\",null]}"}) {
            responseBody = body;

            assertUnavailable(adapter());
        }
        assertNoTextInLogs();
    }

    @Test
    @DisplayName("읽기 시간이 초과되면 DEPENDENCY_UNAVAILABLE")
    void readTimeoutIsUnavailable() {
        delayMillis = 1500;

        assertUnavailable(adapter(Duration.ofMillis(300)));
        assertNoTextInLogs();
    }

    @Test
    @DisplayName("연결할 수 없으면 DEPENDENCY_UNAVAILABLE")
    void connectionRefusedIsUnavailable() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }

        assertUnavailable(new HttpStepSuggestionAdapter(
                client("http://127.0.0.1:" + closedPort, Duration.ofSeconds(1))));
        assertNoTextInLogs();
    }
}
