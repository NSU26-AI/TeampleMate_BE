package com.teamplemate.room;

import static org.assertj.core.api.Assertions.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.security.TokenSecrets;
import com.teamplemate.user.service.UserService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.servlet.context-path=/test")
@Import(PostgresTestConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class InvitePreviewHttpTest {
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired RoomCreationService creation;

    private Level webLevel;
    private Level securityLevel;

    @BeforeEach
    void enableVerboseLogs() {
        var web = (Logger) LoggerFactory.getLogger("org.springframework.web");
        var security = (Logger) LoggerFactory.getLogger("org.springframework.security.web");
        webLevel = web.getLevel(); securityLevel = security.getLevel();
        web.setLevel(Level.TRACE); security.setLevel(Level.DEBUG);
    }

    @AfterEach
    void restoreLogLevels() {
        ((Logger) LoggerFactory.getLogger("org.springframework.web")).setLevel(webLevel);
        ((Logger) LoggerFactory.getLogger("org.springframework.security.web")).setLevel(securityLevel);
    }

    @Test
    void actualServletContainerHandlesContextPathAndNeverLogsRawToken(CapturedOutput output) throws Exception {
        long user = users.signIn("preview-http-" + UUID.randomUUID(), "시험사용자");
        long room = Long.parseLong(creation.create(user, UUID.randomUUID().toString(), new RoomInput("HTTP 확인 방",
                OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장별명", true, true)).body().id());
        String token = TokenSecrets.random();
        long invite = jdbc.queryForObject("""
                INSERT INTO room_invites(room_id, token_hash, expires_at, created_at, updated_at)
                VALUES (?, ?, now() + interval '7 days', now(), now()) RETURNING id
                """, Long.class, room, TokenSecrets.hash(token));
        URI url = URI.create("http://localhost:" + port + "/test/api/v1/invites/" + token);
        try (var http = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(url).GET().build();
            var valid = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(valid.statusCode()).isEqualTo(200);
            assertThat(valid.body()).contains("HTTP 확인 방").doesNotContain(token);
            assertThat(valid.headers().firstValue("Cache-Control")).contains("no-store");
            jdbc.update("UPDATE room_invites SET revoked_at = now() WHERE id = ?", invite);
            var revoked = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(revoked.statusCode()).isEqualTo(410);
            assertThat(revoked.body()).contains("INVITE_EXPIRED").doesNotContain(token);
        }
        assertThat(output.getAll()).doesNotContain(token).contains("/api/v1/invites/redacted");
    }
}
