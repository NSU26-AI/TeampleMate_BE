package com.teamplemate.room;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.auth.port.KakaoPort;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class RoomJoinHttpTest {
    private static final String ORIGIN = "https://app.example.test";
    @LocalServerPort int port;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean KakaoPort kakao;
    private HttpClient http;
    private Level webLevel;
    private Level securityLevel;

    @BeforeEach
    void setup() {
        http = HttpClient.newHttpClient();
        when(kakao.authorizeUrl(anyString())).thenAnswer(call ->
                "https://kauth.kakao.com/oauth/authorize?state=" + call.getArgument(0));
        when(kakao.exchange(anyString())).thenAnswer(call ->
                new KakaoPort.Identity("join-http-" + call.getArgument(0), "시험사용자"));
        var web = (Logger) LoggerFactory.getLogger("org.springframework.web");
        var security = (Logger) LoggerFactory.getLogger("org.springframework.security.web");
        webLevel = web.getLevel();
        securityLevel = security.getLevel();
        web.setLevel(Level.TRACE);
        security.setLevel(Level.DEBUG);
    }

    @AfterEach
    void cleanup() {
        ((Logger) LoggerFactory.getLogger("org.springframework.web")).setLevel(webLevel);
        ((Logger) LoggerFactory.getLogger("org.springframework.security.web")).setLevel(securityLevel);
        http.close();
    }

    @Test
    void loginCreateInviteConfirmJoinReplayAndRevokeOverHttp(CapturedOutput output) throws Exception {
        String owner = login("owner-" + UUID.randomUUID());
        String guest = login("guest-" + UUID.randomUUID());
        String guestId = field(expect(send("GET", "/api/v1/users/me", guest, null, null), 200), "id");

        var roomBody = json.writeValueAsString(Map.of(
                "name", "HTTP 초대 방", "deadlineAt", Instant.now().plus(10, ChronoUnit.DAYS).toString(),
                "timezone", "Asia/Seoul", "nickname", "방장별명",
                "shareSchedule", true, "acceptContributionNotice", true));
        String room = field(expect(send("POST", "/api/v1/rooms", owner, key(), roomBody), 201), "id");
        String base = "/api/v1/rooms/" + room;
        var issued = expect(send("POST", base + "/invites", owner, key(), null), 201);
        String invite = field(issued, "id");
        String url = field(issued, "url");
        String token = url.substring(url.lastIndexOf('/') + 1);
        var preview = expect(send("GET", "/api/v1/invites/" + token, null, null, null), 200);
        assertThat(field(preview, "roomName")).isEqualTo("HTTP 초대 방");
        assertThat(preview.body()).doesNotContain(token);

        String joinBody = json.writeValueAsString(Map.of("token", token, "nickname", "팀원별명",
                "shareSchedule", true, "acceptContributionNotice", true));
        var malformed = expect(send("POST", "/api/v1/room-memberships", guest, key(),
                joinBody.substring(0, joinBody.length() - 1) + ",\"unexpected\":true}"), 400);
        assertThat(malformed.body()).doesNotContain(token);
        String joinKey = key();
        var missing = expect(send("POST", "/api/v1/room-memberships", guest, joinKey, joinBody), 409);
        assertThat(field(missing, "code")).isEqualTo("TIMETABLE_REQUIRED");

        // 앞선 시간표 인식 단계에서 생성되는 DRAFT를 준비하고 확정 API는 HTTP로 호출한다.
        long draft = jdbc.queryForObject("""
                INSERT INTO timetables(user_id, version, state, created_at, updated_at)
                VALUES (?, 1, 'DRAFT', now(), now()) RETURNING id
                """, Long.class, Long.parseLong(guestId));
        String confirmation = """
                {"version":1,"events":[{"kind":"CLASS","title":"자료구조","recurrence":"WEEKLY",
                 "dayOfWeek":2,"startTime":"09:00","endTime":"10:30","validFrom":"2026-09-01",
                 "validUntil":"2027-12-31","timezone":"Asia/Seoul"}]}
                """;
        var confirmed = expect(send("PUT", "/api/v1/users/me/timetables/" + draft + "/confirmation",
                guest, key(), confirmation), 200);
        assertThat(field(confirmed, "state")).isEqualTo("CONFIRMED");

        var joined = expect(send("POST", "/api/v1/room-memberships", guest, joinKey, joinBody), 201);
        assertThat(field(joined, "id")).isEqualTo(room);
        assertThat(joined.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(joined.body()).doesNotContain(token);
        var replay = expect(send("POST", "/api/v1/room-memberships", guest, joinKey, joinBody), 201);
        assertThat(json.readTree(replay.body())).isEqualTo(json.readTree(joined.body()));
        assertThat(field(expect(send("POST", "/api/v1/room-memberships", guest, key(), joinBody), 200), "id"))
                .isEqualTo(room);
        assertThat(field(expect(send("GET", base, guest, null, null), 200), "id")).isEqualTo(room);
        var members = expect(send("GET", base + "/members", guest, null, null), 200);
        assertThat(members.body()).contains("팀원별명", "방장별명");

        expect(send("DELETE", base + "/invites/" + invite, owner, null, null), 204);
        var revoked = expect(send("POST", "/api/v1/room-memberships", guest, joinKey, joinBody), 410);
        assertThat(field(revoked, "code")).isEqualTo("INVITE_EXPIRED");
        expect(send("GET", base, guest, null, null), 200);
        assertThat(output.getAll()).doesNotContain(token).contains("/api/v1/invites/redacted");
    }

    private String login(String code) throws Exception {
        var start = expect(send("GET", "/api/v1/auth/kakao/authorize", null, null, null), 200);
        String stateCookie = cookie(start, "__Host-tm_state");
        String query = URI.create(field(start, "authorizeUrl")).getRawQuery();
        String state = query.substring("state=".length());
        var callback = expect(send("GET", "/api/v1/auth/kakao/callback?code=" + code + "&state=" + state,
                null, null, null, "Cookie", stateCookie), 303);
        String refreshCookie = cookie(callback, "__Host-tm_refresh");
        var csrf = expect(send("GET", "/api/v1/auth/csrf", null, null, null,
                "Cookie", refreshCookie, "Origin", ORIGIN), 200);
        var refreshed = expect(send("POST", "/api/v1/auth/refresh", null, null, null,
                "Cookie", refreshCookie, "Origin", ORIGIN, "X-CSRF-Token", field(csrf, "csrfToken")), 200);
        return field(refreshed, "accessToken");
    }

    private HttpResponse<String> send(String method, String path, String access, String key, String body,
            String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        if (access != null) request.header("Authorization", "Bearer " + access);
        if (key != null) request.header("Idempotency-Key", key);
        if (body != null) request.header("Content-Type", "application/json");
        for (int i = 0; i < headers.length; i += 2) request.header(headers[i], headers[i + 1]);
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> expect(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as("HTTP status, expected %s", status).isEqualTo(status);
        return response;
    }
    private String field(HttpResponse<String> response, String field) {
        return json.readTree(response.body()).get(field).asString();
    }
    private String cookie(HttpResponse<String> response, String name) {
        return response.headers().allValues("Set-Cookie").stream()
                .filter(value -> value.startsWith(name + "=")).findFirst().orElseThrow()
                .split(";", 2)[0];
    }
    private String key() { return UUID.randomUUID().toString(); }
}
