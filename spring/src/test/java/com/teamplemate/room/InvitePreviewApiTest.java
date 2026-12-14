package com.teamplemate.room;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.shared.security.TokenSecrets;
import com.teamplemate.user.service.UserService;
import java.net.URI;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class InvitePreviewApiTest {
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService creation;
    @MockitoSpyBean Clock clock;
    private Level webLevel;
    private Level securityLevel;
    private long userId;
    private long roomId;
    private long inviteId;
    private String token;

    @BeforeEach
    void setup() throws Exception {
        var web = (Logger) LoggerFactory.getLogger("org.springframework.web");
        var security = (Logger) LoggerFactory.getLogger("org.springframework.security.web");
        webLevel = web.getLevel(); securityLevel = security.getLevel();
        web.setLevel(Level.TRACE); security.setLevel(Level.DEBUG);
        userId = users.signIn("preview-test-" + UUID.randomUUID(), "초대테스트");
        roomId = room(userId, "미리보기 방");
        JsonNode issued = issue(roomId);
        inviteId = Long.parseLong(issued.get("id").asString());
        token = token(issued);
    }

    @AfterEach
    void restoreLogLevels() {
        ((Logger) LoggerFactory.getLogger("org.springframework.web")).setLevel(webLevel);
        ((Logger) LoggerFactory.getLogger("org.springframework.security.web")).setLevel(securityLevel);
    }

    @Test
    void anonymousPreviewReturnsOnlyMinimumContractFieldsAndExactNotice(CapturedOutput output) throws Exception {
        JsonNode body = preview(token);
        assertThat(body.size()).isEqualTo(3);
        assertThat(body.get("roomName").asString()).isEqualTo("미리보기 방");
        assertThat(OffsetDateTime.parse(body.get("deadlineAt").asString()).toInstant())
                .isEqualTo(Instant.parse("2027-01-01T00:00:00Z"));
        assertThat(body.get("contributionNotice").asString()).isEqualTo("방에서의 협업 활동이 기여 기록으로 남습니다.");
        assertThat(body.toString()).doesNotContain(token, "roomId", "memberId", "owner", "nickname", "tokenHash", "token_hash", "expiresAt");
        assertThat(output.getAll()).doesNotContain(token).contains("/api/v1/invites/redacted");
    }

    @Test
    void previewNeverChangesInviteRoomMembershipOrIdempotencyRecords() throws Exception {
        var invite = invite();
        var room = jdbc.queryForMap("SELECT * FROM rooms WHERE id = ?", roomId);
        var member = jdbc.queryForMap("SELECT * FROM room_members WHERE room_id = ?", roomId);
        int records = jdbc.queryForObject("SELECT count(*) FROM idempotency_records", Integer.class);
        preview(token); preview(token);
        assertThat(invite()).isEqualTo(invite);
        assertThat(jdbc.queryForMap("SELECT * FROM rooms WHERE id = ?", roomId)).isEqualTo(room);
        assertThat(jdbc.queryForMap("SELECT * FROM room_members WHERE room_id = ?", roomId)).isEqualTo(member);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_records", Integer.class)).isEqualTo(records);
    }

    @Test
    void tokenSelectsItsOwnRoomAndReflectsCurrentPublicRoomSettings() throws Exception {
        long other = room(userId, "다른 방 이름");
        String otherToken = token(issue(other));
        assertThat(preview(otherToken).get("roomName").asString()).isEqualTo("다른 방 이름");
        assertThat(preview(token).get("roomName").asString()).isEqualTo("미리보기 방");
        jdbc.update("UPDATE rooms SET name = '변경된 방', deadline_at = '2027-02-01T12:00:00+09:00', timezone = 'America/New_York' WHERE id = ?", roomId);
        JsonNode changed = preview(token);
        assertThat(changed.get("roomName").asString()).isEqualTo("변경된 방");
        assertThat(OffsetDateTime.parse(changed.get("deadlineAt").asString()).toInstant())
                .isEqualTo(Instant.parse("2027-02-01T03:00:00Z"));
    }

    @ParameterizedTest
    @ValueSource(longs = {-1000, 0, 1000})
    void expiryIsExclusiveAtServerClockBoundary(long nanos) throws Exception {
        Instant now = Instant.parse("2026-12-15T00:00:00Z");
        doReturn(now).when(clock).instant();
        jdbc.update("UPDATE room_invites SET created_at = ?, expires_at = ? WHERE id = ?",
                Timestamp.from(now.minusSeconds(604800)), Timestamp.from(now.plusNanos(nanos)), inviteId);
        if (nanos > 0) preview(token);
        else error(request(token), 410, "INVITE_EXPIRED");
    }

    @Test
    void revocationIsImmediateAndNewlyIssuedLinkStillWorks() throws Exception {
        mvc.perform(delete("/api/v1/rooms/{roomId}/invites/{inviteId}", roomId, inviteId)
                .header("Authorization", bearer())).andExpect(status().isNoContent());
        var before = invite();
        error(request(token), 410, "INVITE_EXPIRED");
        assertThat(invite()).isEqualTo(before);
        String newToken = token(issue(roomId));
        assertThat(newToken).isNotEqualTo(token);
        preview(newToken);
        error(request(token), 410, "INVITE_EXPIRED");
    }

    @Test
    void demoClockAndWithdrawnOwnerDoNotChangePublicInviteValidity() throws Exception {
        jdbc.update("UPDATE rooms SET is_demo = true, demo_clock_at = '2040-01-01T00:00:00Z' WHERE id = ?", roomId);
        jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", userId);
        preview(token);
        jdbc.update("UPDATE room_invites SET created_at = now() - interval '8 days', expires_at = now() - interval '1 day' WHERE id = ?", inviteId);
        jdbc.update("UPDATE rooms SET demo_clock_at = '2000-01-01T00:00:00Z' WHERE id = ?", roomId);
        error(request(token), 410, "INVITE_EXPIRED");
    }

    @Test
    void optionalBadOrExpiredCredentialsDoNotBlockPublicPreviewButOtherApisStayPrivate(CapturedOutput output) throws Exception {
        mvc.perform(get("/api/v1/invites/{token}", token).header("Authorization", "Bearer invalid"))
                .andExpect(status().isOk());
        error(mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer invalid")), 401, "UNAUTHENTICATED");
        error(mvc.perform(get("/api/v1/rooms/" + roomId)), 401, "UNAUTHENTICATED");
        error(mvc.perform(post("/api/v1/invites/" + token)), 401, "UNAUTHENTICATED");
        error(mvc.perform(get("/api/v1/invites/" + token + "/members")), 401, "UNAUTHENTICATED");
        assertThat(output.getAll()).doesNotContain(token);
    }

    @ParameterizedTest
    @ValueSource(strings = {"short", "redacted", "a.b", "!invalid!", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    void malformedTokenIs404AndNeverEchoed(String value) throws Exception {
        error(request(value), 404, "RESOURCE_NOT_FOUND");
    }

    @Test
    void unknownAndTamperedTokensAre404AndNeverLogged(CapturedOutput output) throws Exception {
        String unknown = TokenSecrets.random();
        error(request(unknown), 404, "RESOURCE_NOT_FOUND");
        String modified = (token.charAt(0) == 'A' ? "B" : "A") + token.substring(1);
        error(request(modified), 404, "RESOURCE_NOT_FOUND");
        assertThat(output.getAll()).doesNotContain(token, unknown, modified);
    }

    @Test
    void browserPublicCorsWorksOnlyForConfiguredOrigin() throws Exception {
        mvc.perform(get("/api/v1/invites/{token}", token).header("Origin", "https://app.example.test"))
                .andExpect(status().isOk()).andExpect(header().string("Access-Control-Allow-Origin", "https://app.example.test"));
        error(mvc.perform(get("/api/v1/invites/{token}", token).header("Origin", "https://evil.test")), 403, "FORBIDDEN");
    }

    @Test
    void queryAndIdentityHeadersCannotSelectAnotherTokenOrRoom(CapturedOutput output) throws Exception {
        String unknown = TokenSecrets.random();
        error(mvc.perform(get("/api/v1/invites/{token}", unknown).param("token", token)
                .param("roomId", Long.toString(roomId)).header("X-User-Id", userId)), 404, "RESOURCE_NOT_FOUND");
        assertThat(output.getAll()).doesNotContain(token, unknown);
    }

    private Map<String, Object> invite() { return jdbc.queryForMap("SELECT * FROM room_invites WHERE id = ?", inviteId); }
    private String bearer() { return "Bearer " + tokens.issue(userId).accessToken(); }
    private long room(long user, String name) {
        return Long.parseLong(creation.create(user, UUID.randomUUID().toString(), new RoomInput(name,
                OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장별명", true, true)).body().id());
    }
    private JsonNode issue(long room) throws Exception {
        return json.readTree(mvc.perform(post("/api/v1/rooms/{roomId}/invites", room).header("Authorization", bearer())
                .header("Idempotency-Key", UUID.randomUUID().toString())).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
    }
    private String token(JsonNode invite) {
        String path = URI.create(invite.get("url").asString()).getPath();
        return path.substring(path.lastIndexOf('/') + 1);
    }
    private ResultActions request(String value) throws Exception { return mvc.perform(get("/api/v1/invites/{token}", value)); }
    private JsonNode preview(String value) throws Exception {
        return json.readTree(request(value).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString());
    }
    private void error(ResultActions result, int status, String code) throws Exception {
        var response = result.andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.fieldErrors").isArray()).andReturn().getResponse();
        JsonNode body = json.readTree(response.getContentAsString());
        assertThat(body.size()).isEqualTo(4);
        assertThat(body.get("requestId").asString()).isEqualTo(response.getHeader("X-Request-Id"));
        assertThat(body.toString()).doesNotContain(token);
    }
}
