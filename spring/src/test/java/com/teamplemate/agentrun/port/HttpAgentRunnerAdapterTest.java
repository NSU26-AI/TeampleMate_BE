/*
 * HttpAgentRunnerAdapter(POST /internal/v1/runs) 단위 테스트(이슈 #34 Task 2).
 * 스프링 컨텍스트 없이 JDK HttpServer 스텁에 RestClient를 붙인다. 스텁은 받은 요청을 적고 정한 응답을 돌려준다.
 * 재개(POST /internal/v1/runs/{runId}/resume, 이슈 #51)는 경로만 다르고 본문·오류·로그 규칙이 run과 같다.
 * 계약: stopReason 4종(INTERRUPTED 포함)은 같은 이름의 RunOutcome, 그 밖의 값과 200이 아닌 응답, 연결 실패, 시간 초과는
 *       ApiException(DEPENDENCY_UNAVAILABLE). 로그와 예외에는 context 값이 남지 않는다.
 */
package com.teamplemate.agentrun.port;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpServer;
import com.teamplemate.agentrun.entity.RunVisibility;
import com.teamplemate.agentrun.port.AgentRunnerPort.RunResult;
import com.teamplemate.agentrun.service.RunLaunch;
import com.teamplemate.agentrun.service.RunOutcome;
import com.teamplemate.agentrun.service.TriggerType;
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
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

class HttpAgentRunnerAdapterTest {

    private static final String TOKEN = "test-service-token";
    private static final String SECRET = "secret-reply-text-9z8y";

    private record Received(String method, String path, String authorization, String contentType, String body) {}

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
        responseBody = reply("COMPLETED");
        delayMillis = 0;
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/", exchange -> {
            byte[] in = exchange.getRequestBody().readAllBytes();
            synchronized (received) {
                received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION),
                        exchange.getRequestHeaders().getFirst(HttpHeaders.CONTENT_TYPE),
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
        // 어댑터가 남기는 로그를 모은다(루트에 붙여 어떤 로거의 출력이든 잡는다)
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
        // 루트 로그 수준을 되돌린다. 안 그러면 뒤에 도는 다른 테스트의 로그 단언이 DEBUG 로그에 깨진다
        root.setLevel(originalRootLevel);
    }

    private static String reply(String stopReason) {
        return "{\"stopReason\":\"" + stopReason + "\",\"modelId\":\"test-model\",\"promptVersion\":\"run.v1\"}";
    }

    private RestClient client(String baseUrl, Duration readTimeout) {
        HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2)).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(readTimeout);
        return RestClient.builder().requestFactory(factory).baseUrl(baseUrl)
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN).build();
    }

    private HttpAgentRunnerAdapter adapter() {
        return new HttpAgentRunnerAdapter(client("http://127.0.0.1:" + stub.getAddress().getPort(),
                Duration.ofSeconds(3)));
    }

    private static RunLaunch launch(Map<String, String> context) {
        return new RunLaunch(1L, 2L, TriggerType.REPLY, "9", RunVisibility.TEAM, null, "room:2", context);
    }

    private void assertUnavailable(HttpAgentRunnerAdapter adapter) {
        assertThatThrownBy(() -> adapter.run(launch(Map.of())))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
    }

    @Test
    @DisplayName("200 COMPLETED는 RunResult(COMPLETED)")
    void completed() {
        assertThat(adapter().run(launch(Map.of()))).isEqualTo(new RunResult(RunOutcome.COMPLETED));
    }

    @Test
    @DisplayName("200 TOOL_BUDGET_EXCEEDED는 RunResult(TOOL_BUDGET_EXCEEDED)")
    void toolBudgetExceeded() {
        responseBody = reply("TOOL_BUDGET_EXCEEDED");

        assertThat(adapter().run(launch(Map.of()))).isEqualTo(new RunResult(RunOutcome.TOOL_BUDGET_EXCEEDED));
    }

    @Test
    @DisplayName("200 TOOL_RESULT_UNKNOWN은 RunResult(TOOL_RESULT_UNKNOWN)")
    void toolResultUnknown() {
        responseBody = reply("TOOL_RESULT_UNKNOWN");

        assertThat(adapter().run(launch(Map.of()))).isEqualTo(new RunResult(RunOutcome.TOOL_RESULT_UNKNOWN));
    }

    @Test
    @DisplayName("202는 본문이 정상이어도 DEPENDENCY_UNAVAILABLE")
    void acceptedIsUnavailable() {
        status = 202;

        assertUnavailable(adapter());
    }

    @Test
    @DisplayName("500은 DEPENDENCY_UNAVAILABLE")
    void serverErrorIsUnavailable() {
        status = 500;
        responseBody = "{\"detail\":\"boom\"}";

        assertUnavailable(adapter());
    }

    @Test
    @DisplayName("401·422·503도 DEPENDENCY_UNAVAILABLE")
    void otherNonOkStatusIsUnavailable() {
        for (int s : new int[] {401, 422, 503}) {
            status = s;

            assertUnavailable(adapter());
        }
    }

    @Test
    @DisplayName("모르는 stopReason(ERROR 포함)은 DEPENDENCY_UNAVAILABLE")
    void unknownStopReasonIsUnavailable() {
        for (String reason : new String[] {"ERROR", "SOMETHING_NEW", ""}) {
            responseBody = reply(reason);

            assertUnavailable(adapter());
        }
    }

    @Test
    @DisplayName("200이어도 본문이 비었거나 읽을 수 없거나 stopReason이 빠지면 DEPENDENCY_UNAVAILABLE")
    void unreadableBodyIsUnavailable() {
        for (String body : new String[] {"", "not-json", "{}", "{\"stopReason\":null}"}) {
            responseBody = body;

            assertUnavailable(adapter());
        }
    }

    @Test
    @DisplayName("연결할 수 없으면 DEPENDENCY_UNAVAILABLE")
    void connectionRefusedIsUnavailable() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }

        assertUnavailable(new HttpAgentRunnerAdapter(
                client("http://127.0.0.1:" + closedPort, Duration.ofSeconds(1))));
    }

    @Test
    @DisplayName("읽기 시간이 초과되면 DEPENDENCY_UNAVAILABLE")
    void readTimeoutIsUnavailable() {
        delayMillis = 1500;

        assertUnavailable(new HttpAgentRunnerAdapter(
                client("http://127.0.0.1:" + stub.getAddress().getPort(), Duration.ofMillis(300))));
    }

    @Test
    @DisplayName("POST /internal/v1/runs에 서비스 토큰(Bearer)과 JSON을 보낸다")
    void sendsPostWithBearerToken() {
        adapter().run(launch(Map.of()));

        assertThat(received).singleElement().satisfies(request -> {
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.path()).isEqualTo("/internal/v1/runs");
            assertThat(request.authorization()).isEqualTo("Bearer " + TOKEN);
            assertThat(request.contentType()).startsWith("application/json");
        });
    }

    @Test
    @DisplayName("요청 본문의 ID는 문자열이고 trigger·visibility·threadId·context가 계약대로 담긴다(TEAM은 privateMemberId null)")
    void requestBodyHasStringIdsAndContext() {
        adapter().run(launch(Map.of("replyText", SECRET)));

        Map<String, Object> body = JsonPath.read(received.get(0).body(), "$");
        assertThat(body).containsOnlyKeys("runId", "roomId", "trigger", "triggerKey", "visibility",
                "privateMemberId", "threadId", "context");
        assertThat(body).containsEntry("runId", "1").containsEntry("roomId", "2").containsEntry("trigger", "REPLY")
                .containsEntry("triggerKey", "9").containsEntry("visibility", "TEAM")
                .containsEntry("privateMemberId", null).containsEntry("threadId", "room:2")
                .containsEntry("context", Map.of("replyText", SECRET));
    }

    @Test
    @DisplayName("PRIVATE 실행은 privateMemberId도 문자열로 보낸다")
    void privateMemberIdIsString() {
        adapter().run(new RunLaunch(5L, 2L, TriggerType.REPLY, null, RunVisibility.PRIVATE, 7L,
                "room:2:private:7", Map.of()));

        Map<String, Object> body = JsonPath.read(received.get(0).body(), "$");
        assertThat(body).containsEntry("visibility", "PRIVATE").containsEntry("privateMemberId", "7")
                .containsEntry("threadId", "room:2:private:7");
    }

    @Test
    @DisplayName("실패해도 로그와 예외에 context 값(답장 글)이 남지 않고 원인 예외도 잇지 않는다")
    void failureDoesNotLeakContext() {
        status = 500;
        responseBody = "{\"detail\":\"" + SECRET + "\"}";

        assertThatThrownBy(() -> adapter().run(launch(Map.of("replyText", SECRET))))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE);
                    assertThat(String.valueOf(e.getMessage())).doesNotContain(SECRET);
                    assertThat(e.getCause()).isNull();
                });
        // 성공 경로의 DEBUG 로그도 함께 확인한다
        responseBody = reply("COMPLETED");
        status = 200;
        adapter().run(launch(Map.of("replyText", SECRET)));

        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage).noneMatch(m -> m.contains(SECRET));
        assertThat(logs.list).extracting(ILoggingEvent::getThrowableProxy).allSatisfy(t -> {
            if (t != null) {
                assertThat(t.getMessage()).doesNotContain(SECRET);
            }
        });
    }

    @Test
    @DisplayName("실패 로그에는 실행 ID가 남는다")
    void failureLogHasRunId() {
        status = 500;

        assertUnavailable(adapter());

        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage).anyMatch(m -> m.contains("runId=1"));
    }

    @Test
    @DisplayName("401과 503은 실패 로그에 상태 코드 숫자만 남고 응답 본문은 남지 않는다")
    void failureLogHasStatusCodeButNotBody() {
        for (int s : new int[] {401, 503}) {
            status = s;
            responseBody = "{\"detail\":\"" + SECRET + "\"}";

            assertUnavailable(adapter());

            assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                    .anyMatch(m -> m.contains("runId=1") && m.contains("status=" + s));
        }
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage).noneMatch(m -> m.contains(SECRET));
    }

    @Test
    @DisplayName("시간 초과는 로그에 예외 클래스 이름만 남는다")
    void timeoutLogHasExceptionClassName() {
        delayMillis = 1500;

        assertUnavailable(new HttpAgentRunnerAdapter(
                client("http://127.0.0.1:" + stub.getAddress().getPort(), Duration.ofMillis(300))));

        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .anyMatch(m -> m.contains("runId=1") && m.contains("Exception"));
    }

    @Test
    @DisplayName("Spring→AI 계약: context의 nowAt을 값 그대로 문자열로 보낸다")
    void sendsNowAtInContext() {
        adapter().run(launch(Map.of("nowAt", "2026-12-14T11:00:00Z")));

        Map<String, Object> body = JsonPath.read(received.get(0).body(), "$");
        assertThat(body).containsEntry("context", Map.of("nowAt", "2026-12-14T11:00:00Z"));
    }

    // ---------------------------------------------------------------------------
    // 중단 결과와 재개(이슈 #51)
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("200 INTERRUPTED는 RunResult(INTERRUPTED)")
    void interrupted() {
        // 승인 대기로 멈춘 실행을 실패(모르는 값)로 처리하면 고충 실행이 FAILED가 되어 재개할 수 없다
        responseBody = reply("INTERRUPTED");

        assertThat(adapter().run(launch(Map.of()))).isEqualTo(new RunResult(RunOutcome.INTERRUPTED));
    }

    @Test
    @DisplayName("resume은 POST /internal/v1/runs/{runId}/resume에 run과 같은 본문을 서비스 토큰과 함께 보낸다")
    void resumePostsSameBodyToResumePath() {
        RunLaunch launch = new RunLaunch(5L, 2L, TriggerType.COMPLAINT_BATCH, "complaint-3",
                RunVisibility.PRIVATE, 7L, "room:2:private:7:complaint:3", Map.of("nowAt", "2026-12-14T11:00:00Z"));

        adapter().run(launch);
        assertThat(adapter().resume(launch)).isEqualTo(new RunResult(RunOutcome.COMPLETED));

        assertThat(received).hasSize(2);
        Received resume = received.get(1);
        assertThat(resume.method()).isEqualTo("POST");
        assertThat(resume.path()).isEqualTo("/internal/v1/runs/5/resume");
        assertThat(resume.authorization()).isEqualTo("Bearer " + TOKEN);
        assertThat(resume.contentType()).startsWith("application/json");
        Map<String, Object> runBody = JsonPath.read(received.get(0).body(), "$");
        Map<String, Object> resumeBody = JsonPath.read(resume.body(), "$");
        assertThat(resumeBody).isEqualTo(runBody);
    }

    @Test
    @DisplayName("resume의 실패(200 아님, 모르는 stopReason)는 DEPENDENCY_UNAVAILABLE이고 로그에 context와 본문이 남지 않는다")
    void resumeFailureIsUnavailableWithoutLeak() {
        RunLaunch launch = launch(Map.of("replyText", SECRET));
        for (int s : new int[] {202, 409, 503}) {
            status = s;
            responseBody = "{\"detail\":\"" + SECRET + "\"}";

            assertThatThrownBy(() -> adapter().resume(launch))
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE);
                        assertThat(e.getCause()).isNull();
                    });
            assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                    .anyMatch(m -> m.contains("runId=1") && m.contains("status=" + s));
        }
        status = 200;
        responseBody = reply("ERROR");

        assertThatThrownBy(() -> adapter().resume(launch))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage).noneMatch(m -> m.contains(SECRET));
    }

    @Test
    @DisplayName("실행 어댑터는 읽기 제한이 긴 aiRunRestClient 빈을 주입받는다")
    void usesRunRestClientBean() {
        // 검토를 3번 거치는 고충 실행은 공용 클라이언트의 90초를 넘는다. 300초 자체는 시간이 걸려 여기서 재지 않는다
        Qualifier qualifier = HttpAgentRunnerAdapter.class.getConstructors()[0].getParameters()[0]
                .getAnnotation(Qualifier.class);

        assertThat(qualifier).isNotNull();
        assertThat(qualifier.value()).isEqualTo("aiRunRestClient");
    }
}
