package com.teamplemate.room;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestConfig.class)
class RoomInviteRevocationApiTest {
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService creation;
    @Autowired PlatformTransactionManager transactions;
    private long ownerUser;
    private long ownerMember;
    private long roomId;
    private long inviteId;
    private long memberUser;
    private long memberId;
    private String issueKey;
    private JsonNode issued;

    @BeforeEach
    void setup() throws Exception {
        ownerUser = user();
        roomId = room(ownerUser);
        ownerMember = jdbc.queryForObject("SELECT owner_member_id FROM rooms WHERE id = ?", Long.class, roomId);
        memberUser = user();
        memberId = jdbc.queryForObject("""
                INSERT INTO room_members(room_id, user_id, nickname, role, status, schedule_consent_at,
                    contribution_notice_at, joined_at, created_at, updated_at)
                VALUES (?, ?, '팀원별명', 'MEMBER', 'ACTIVE', now(), now(), now(), now(), now()) RETURNING id
                """, Long.class, roomId, memberUser);
        issueKey = UUID.randomUUID().toString();
        issued = issue(roomId, ownerUser, issueKey);
        inviteId = Long.parseLong(issued.get("id").asString());
    }

    @Test
    void ownerRevokesWithEmpty204AndPreservesOtherFieldsAndHistory() throws Exception {
        var before = row(inviteId);
        Instant start = Instant.now().minusMillis(1);
        request(Long.toString(roomId), Long.toString(inviteId), ownerUser).andExpect(status().isNoContent())
                .andExpect(content().string("")).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().doesNotExist("Content-Type"));
        var after = row(inviteId);
        Instant revoked = ((Timestamp) after.get("revoked_at")).toInstant();
        assertThat(revoked).isBetween(start, Instant.now());
        assertThat(after.get("updated_at")).isEqualTo(after.get("revoked_at"));
        before.remove("revoked_at"); before.remove("updated_at");
        after.remove("revoked_at"); after.remove("updated_at");
        assertThat(after).isEqualTo(before);
    }

    @Test
    void repeatedRevocationKeepsOriginalTimestampAndOtherInvites() throws Exception {
        long other = Long.parseLong(issue(roomId, ownerUser, UUID.randomUUID().toString()).get("id").asString());
        var otherBefore = row(other);
        request(Long.toString(roomId), Long.toString(inviteId), ownerUser).andExpect(status().isNoContent());
        var first = row(inviteId);
        request(Long.toString(roomId), Long.toString(inviteId), ownerUser).andExpect(status().isNoContent());
        assertThat(row(inviteId)).isEqualTo(first);
        assertThat(row(other)).isEqualTo(otherBefore);
    }

    @Test
    void concurrentRevocationsAre204AndSubsequentRetryIsUnchanged() throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Integer> call = () -> {
                barrier.await(10, TimeUnit.SECONDS);
                return request(Long.toString(roomId), Long.toString(inviteId), ownerUser).andReturn().getResponse().getStatus();
            };
            var a = pool.submit(call); var b = pool.submit(call);
            assertThat(List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS))).containsExactly(204, 204);
        }
        var revoked = row(inviteId);
        assertThat(revoked.get("revoked_at")).isNotNull();
        request(Long.toString(roomId), Long.toString(inviteId), ownerUser).andExpect(status().isNoContent());
        assertThat(row(inviteId)).isEqualTo(revoked);
    }

    @Test
    void expiredInviteCanBeRevokedUsingWallClockInDemoRoom() throws Exception {
        jdbc.update("UPDATE room_invites SET created_at = now() - interval '8 days', expires_at = now() - interval '1 day' WHERE id = ?", inviteId);
        jdbc.update("UPDATE rooms SET is_demo = true, demo_clock_at = '2040-01-01T00:00:00Z' WHERE id = ?", roomId);
        Instant start = Instant.now().minusMillis(1);
        request(Long.toString(roomId), Long.toString(inviteId), ownerUser).andExpect(status().isNoContent());
        assertThat(((Timestamp) row(inviteId).get("revoked_at")).toInstant()).isBetween(start, Instant.now());
    }

    @Test
    void originalIssueReplayDoesNotReactivateOrReplaceRevokedInvite() throws Exception {
        request(Long.toString(roomId), Long.toString(inviteId), ownerUser).andExpect(status().isNoContent());
        var before = row(inviteId);
        assertThat(issue(roomId, ownerUser, issueKey)).isEqualTo(issued);
        assertThat(row(inviteId)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_invites WHERE room_id = ?", Integer.class, roomId)).isEqualTo(1);
    }

    @Test
    void crossRoomAndMissingInviteAre404WithoutChangingEitherRoom() throws Exception {
        long otherRoom = room(ownerUser);
        long otherInvite = Long.parseLong(issue(otherRoom, ownerUser, UUID.randomUUID().toString()).get("id").asString());
        var first = row(inviteId); var other = row(otherInvite);
        error(request(Long.toString(roomId), Long.toString(otherInvite), ownerUser), 404, "RESOURCE_NOT_FOUND");
        error(request(Long.toString(roomId), Long.toString(Long.MAX_VALUE), ownerUser), 404, "RESOURCE_NOT_FOUND");
        assertThat(row(inviteId)).isEqualTo(first);
        assertThat(row(otherInvite)).isEqualTo(other);
    }

    @Test
    void currentOwnerCanRevokeAnInviteIssuedByPreviousOwner() throws Exception {
        transferOwner();
        error(request(Long.toString(roomId), Long.toString(inviteId), ownerUser), 403, "FORBIDDEN");
        request(Long.toString(roomId), Long.toString(inviteId), memberUser).andExpect(status().isNoContent());
        assertThat(row(inviteId).get("revoked_at")).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"member", "left", "outsider", "withdrawn", "missing-user", "other-room-owner", "missing-room"})
    void rejectsUnauthenticatedOrNonOwnerAccessWithoutMutation(String scenario) throws Exception {
        long user = memberUser; long room = roomId;
        int status = 403; String code = "FORBIDDEN";
        switch (scenario) {
            case "member" -> { }
            case "left" -> jdbc.update("UPDATE room_members SET status = 'LEFT' WHERE id = ?", memberId);
            case "outsider" -> user = user();
            case "withdrawn" -> {
                user = ownerUser;
                jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", user);
                status = 401; code = "UNAUTHENTICATED";
            }
            case "missing-user" -> { user = Long.MAX_VALUE; status = 401; code = "UNAUTHENTICATED"; }
            case "other-room-owner" -> { user = user(); room(user); }
            case "missing-room" -> { user = ownerUser; room = Long.MAX_VALUE; }
            default -> throw new AssertionError(scenario);
        }
        var before = row(inviteId);
        error(request(Long.toString(room), Long.toString(inviteId), user), status, code);
        assertThat(row(inviteId)).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "01", "+1", "abc", "1.5", " ", "9223372036854775808"})
    void rejectsInvalidRoomAndInviteIds(String invalid) throws Exception {
        var before = row(inviteId);
        error(request(invalid, Long.toString(inviteId), ownerUser), 400, "VALIDATION_ERROR");
        error(request(Long.toString(roomId), invalid, ownerUser), 400, "VALIDATION_ERROR");
        assertThat(row(inviteId)).isEqualTo(before);
    }

    @Test
    void rejectsSpoofedIdentityInvalidJwtAndRequestBody() throws Exception {
        var before = row(inviteId);
        error(mvc.perform(delete(path()).header("X-User-Id", ownerUser)), 401, "UNAUTHENTICATED");
        error(mvc.perform(delete(path()).header("Authorization", "Bearer invalid")), 401, "UNAUTHENTICATED");
        error(mvc.perform(delete(path()).header("Authorization", bearer(memberUser)).header("X-User-Id", ownerUser)), 403, "FORBIDDEN");
        error(mvc.perform(delete(path()).header("Authorization", bearer(ownerUser)).contentType("application/json")
                .content("{\"revokedAt\":\"2040-01-01T00:00:00Z\"}")), 400, "VALIDATION_ERROR");
        assertThat(row(inviteId)).isEqualTo(before);
    }

    @Test
    void browserPreflightAndDeleteAcceptConfiguredOriginOnly() throws Exception {
        mvc.perform(options(path()).header("Origin", "https://app.example.test")
                        .header("Access-Control-Request-Method", "DELETE").header("Access-Control-Request-Headers", "Authorization"))
                .andExpect(status().isOk()).andExpect(header().string("Access-Control-Allow-Origin", "https://app.example.test"))
                .andExpect(header().string("Access-Control-Allow-Credentials", "true"))
                .andExpect(header().string("Access-Control-Allow-Methods", org.hamcrest.Matchers.containsString("DELETE")));
        error(mvc.perform(options(path()).header("Origin", "https://evil.test")
                .header("Access-Control-Request-Method", "DELETE")), 403, "FORBIDDEN");
        error(mvc.perform(delete(path()).header("Origin", "https://evil.test").header("Authorization", bearer(ownerUser))), 403, "FORBIDDEN");
        assertThat(row(inviteId).get("revoked_at")).isNull();
        mvc.perform(delete(path()).header("Origin", "https://app.example.test").header("Authorization", bearer(ownerUser)))
                .andExpect(status().isNoContent()).andExpect(content().string(""));
    }

    private void transferOwner() {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.update("UPDATE room_members SET role = 'MEMBER' WHERE id = ?", ownerMember);
            jdbc.update("UPDATE room_members SET role = 'OWNER' WHERE id = ?", memberId);
            jdbc.update("UPDATE rooms SET owner_member_id = ? WHERE id = ?", memberId, roomId);
        });
    }
    private Map<String, Object> row(long id) { return jdbc.queryForMap("SELECT * FROM room_invites WHERE id = ?", id); }
    private long user() { return users.signIn("revoke-test-" + UUID.randomUUID(), "폐기테스트"); }
    private long room(long user) {
        return Long.parseLong(creation.create(user, UUID.randomUUID().toString(), new RoomInput("초대 폐기 방",
                OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장별명", true, true)).body().id());
    }
    private String bearer(long user) { return "Bearer " + tokens.issue(user).accessToken(); }
    private String path() { return "/api/v1/rooms/" + roomId + "/invites/" + inviteId; }
    private JsonNode issue(long room, long user, String key) throws Exception {
        return json.readTree(mvc.perform(post("/api/v1/rooms/{roomId}/invites", room).header("Authorization", bearer(user))
                .header("Idempotency-Key", key)).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
    }
    private ResultActions request(String room, String invite, long user) throws Exception {
        return mvc.perform(delete("/api/v1/rooms/{roomId}/invites/{inviteId}", room, invite).header("Authorization", bearer(user)));
    }
    private void error(ResultActions result, int status, String code) throws Exception {
        var response = result.andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.fieldErrors").isArray()).andReturn().getResponse();
        JsonNode body = json.readTree(response.getContentAsString());
        assertThat(body.size()).isEqualTo(4);
        assertThat(body.get("requestId").asString()).isEqualTo(response.getHeader("X-Request-Id"));
    }
}
