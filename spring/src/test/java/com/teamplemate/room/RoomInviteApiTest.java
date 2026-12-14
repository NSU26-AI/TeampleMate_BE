package com.teamplemate.room;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.entity.RoomInvite;
import com.teamplemate.room.repository.RoomInviteRepository;
import com.teamplemate.room.service.InviteLinks;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.shared.security.TokenSecrets;
import com.teamplemate.user.service.UserService;
import jakarta.persistence.EntityManager;
import java.net.URI;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestConfig.class)
class RoomInviteApiTest {
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService creation;
    @Autowired IdempotencyService idempotency;
    @Autowired EntityManager entities;
    @Autowired PlatformTransactionManager transactions;
    @MockitoSpyBean RoomInviteRepository invites;
    @MockitoSpyBean InviteLinks links;
    private long roomId;
    private long ownerUser;
    private long ownerMember;
    private long memberUser;
    private long memberId;

    @BeforeEach
    void setup() {
        ownerUser = user();
        roomId = room(ownerUser);
        ownerMember = jdbc.queryForObject("SELECT owner_member_id FROM rooms WHERE id = ?", Long.class, roomId);
        memberUser = user();
        memberId = jdbc.queryForObject("""
                INSERT INTO room_members(room_id, user_id, nickname, role, status, schedule_consent_at,
                    contribution_notice_at, joined_at, created_at, updated_at)
                VALUES (?, ?, '팀원별명', 'MEMBER', 'ACTIVE', now(), now(), now(), now(), now()) RETURNING id
                """, Long.class, roomId, memberUser);
    }

    @Test
    void ownerReceivesOnlyInviteFieldsAndSevenDayWallClockExpiry() throws Exception {
        var roomBefore = jdbc.queryForMap("SELECT * FROM rooms WHERE id = ?", roomId);
        Instant before = Instant.now();
        var response = request(Long.toString(roomId), ownerUser, "first")
                .andExpect(status().isCreated()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse();
        JsonNode body = json.readTree(response.getContentAsString());
        assertThat(body.size()).isEqualTo(3);
        assertThat(body.get("id").isString()).isTrue();
        assertThat(body.get("id").asString()).matches("[1-9][0-9]*");
        URI uri = URI.create(body.get("url").asString());
        assertThat(uri.getScheme()).isEqualTo("https");
        assertThat(uri.getHost()).isEqualTo("app.example.test");
        assertThat(uri.getQuery()).isNull();
        assertThat(token(body)).matches("[A-Za-z0-9_-]{43}");
        OffsetDateTime expiry = OffsetDateTime.parse(body.get("expiresAt").asString());
        assertThat(expiry.toInstant()).isBetween(before.plus(Duration.ofDays(7)), Instant.now().plus(Duration.ofDays(7)));
        var row = jdbc.queryForMap("SELECT * FROM room_invites WHERE id = ?", Long.parseLong(body.get("id").asString()));
        assertThat(row.get("room_id")).isEqualTo(roomId);
        assertThat(row.get("token_hash")).isEqualTo(TokenSecrets.hash(token(body)));
        assertThat(row.get("revoked_at")).isNull();
        assertThat(((Timestamp) row.get("expires_at")).toInstant()).isEqualTo(expiry.toInstant());
        assertThat(Duration.between(((Timestamp) row.get("created_at")).toInstant(), expiry.toInstant())).isEqualTo(Duration.ofDays(7));
        assertThat(jdbc.queryForMap("SELECT * FROM rooms WHERE id = ?", roomId)).isEqualTo(roomBefore);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void inviteAndIdempotencyTablesNeverStoreRawTokenOrFullUrl(CapturedOutput output) throws Exception {
        JsonNode issued = issue("secret-check");
        String token = token(issued);
        String url = issued.get("url").asString();
        String row = jdbc.queryForObject("SELECT row_to_json(i)::text FROM room_invites i WHERE id = ?", String.class,
                Long.parseLong(issued.get("id").asString()));
        String record = jdbc.queryForObject("SELECT response_body::text FROM idempotency_records WHERE scope = ?", String.class, scope());
        assertThat(row).doesNotContain(token, url);
        assertThat(record).doesNotContain(token, url, "tokenHash", "token_hash").contains("urlPrefix");
        assertThat(output.getAll()).doesNotContain(token, url);
        assertThat(jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_name = 'room_invites'", String.class))
                .containsExactlyInAnyOrder("id", "room_id", "token_hash", "expires_at", "revoked_at", "created_at", "updated_at");
    }

    @Test
    void retryReturnsIdenticalBodyAndOnlyOneInvite() throws Exception {
        var first = issue("same");
        assertThat(issue("same")).isEqualTo(first);
        assertThat(inviteCount()).isEqualTo(1);
        assertThat(recordCount()).isEqualTo(1);
    }

    @Test
    void replayKeepsOriginalFrontendUrlPrefix() throws Exception {
        JsonNode first = issue("origin-change");
        doReturn("https://changed.example.test/invites/").when(links).urlPrefix();
        assertThat(issue("origin-change")).isEqualTo(first);
        assertThat(inviteCount()).isEqualTo(1);
    }

    @Test
    void newKeyIssuesDistinctLinkAndPreservesExistingLinkAndExpiry() throws Exception {
        JsonNode first = issue("first");
        var row = jdbc.queryForMap("SELECT * FROM room_invites WHERE id = ?", Long.parseLong(first.get("id").asString()));
        JsonNode second = issue("second");
        assertThat(second.get("id")).isNotEqualTo(first.get("id"));
        assertThat(second.get("url")).isNotEqualTo(first.get("url"));
        assertThat(inviteCount()).isEqualTo(2);
        assertThat(jdbc.queryForMap("SELECT * FROM room_invites WHERE id = ?", Long.parseLong(first.get("id").asString()))).isEqualTo(row);
        assertThat(issue("first")).isEqualTo(first);
    }

    @Test
    void sameKeyIsIsolatedByRoomAndOwner() throws Exception {
        JsonNode first = issue("same");
        long sameOwnerRoom = room(ownerUser);
        long otherUser = user();
        long otherRoom = room(otherUser);
        for (var entry : List.of(Map.entry(sameOwnerRoom, ownerUser), Map.entry(otherRoom, otherUser))) {
            var response = request(Long.toString(entry.getKey()), entry.getValue(), "same").andExpect(status().isCreated())
                    .andReturn().getResponse();
            JsonNode other = json.readTree(response.getContentAsString());
            assertThat(other.get("id")).isNotEqualTo(first.get("id"));
            assertThat(other.get("url")).isNotEqualTo(first.get("url"));
        }
        assertThat(inviteCount()).isEqualTo(1);
    }

    @Test
    void demoClockDoesNotChangeSecurityExpiry() throws Exception {
        jdbc.update("UPDATE rooms SET is_demo = true, demo_clock_at = '2040-01-01T00:00:00Z' WHERE id = ?", roomId);
        Instant before = Instant.now();
        assertThat(OffsetDateTime.parse(issue("demo").get("expiresAt").asString()).toInstant())
                .isBetween(before.plus(Duration.ofDays(7)), Instant.now().plus(Duration.ofDays(7)));
    }

    @Test
    void expiredIdempotencyRecordAllowsNewIssueWithoutRevokingOldLink() throws Exception {
        JsonNode first = issue("expired-key");
        jdbc.update("UPDATE idempotency_records SET created_at = now() - interval '2 days', expires_at = now() - interval '1 second' WHERE scope = ?", scope());
        JsonNode second = issue("expired-key");
        assertThat(second.get("id")).isNotEqualTo(first.get("id"));
        assertThat(second.get("url")).isNotEqualTo(first.get("url"));
        assertThat(inviteCount()).isEqualTo(2);
        assertThat(recordCount()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_invites WHERE room_id = ? AND revoked_at IS NULL", Integer.class, roomId))
                .isEqualTo(2);
    }

    @Test
    void concurrentRetryIs409ThenReplaysTheSingleCommittedInvite() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            started.countDown();
            if (!release.await(15, TimeUnit.SECONDS)) throw new AssertionError("동시 요청 해제 시간 초과");
            RoomInvite invite = call.getArgument(0);
            entities.persist(invite);
            entities.flush();
            return invite;
        }).when(invites).saveAndFlush(any(RoomInvite.class));
        String firstBody;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> request(Long.toString(roomId), ownerUser, "concurrent").andReturn().getResponse());
            try {
                assertThat(started.await(15, TimeUnit.SECONDS)).isTrue();
                var duplicate = pool.submit(() -> {
                    error(request(Long.toString(roomId), ownerUser, "concurrent"), 409, "REQUEST_IN_PROGRESS");
                    return true;
                });
                assertThat(duplicate.get(5, TimeUnit.SECONDS)).isTrue();
                assertThat(inviteCount()).isZero();
            } finally { release.countDown(); }
            var response = first.get(10, TimeUnit.SECONDS);
            assertThat(response.getStatus()).isEqualTo(201);
            firstBody = response.getContentAsString();
        }
        assertThat(issue("concurrent")).isEqualTo(json.readTree(firstBody));
        assertThat(inviteCount()).isEqualTo(1);
    }

    @Test
    void saveFailureRollsBackInviteAndIdempotencyRecordAndAllowsRetry() throws Exception {
        doAnswer(call -> {
            RoomInvite invite = call.getArgument(0);
            entities.persist(invite);
            entities.flush();
            throw new DataIntegrityViolationException("private database detail");
        }).when(invites).saveAndFlush(any(RoomInvite.class));
        error(request(Long.toString(roomId), ownerUser, "rollback"), 500, "INTERNAL_ERROR")
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private database detail"))));
        assertThat(inviteCount()).isZero();
        assertThat(recordCount()).isZero();
        reset(invites);
        issue("rollback");
        assertThat(inviteCount()).isEqualTo(1);
    }

    @Test
    void missingSecretFailsClosedWithoutWritingAnything() throws Exception {
        doThrow(new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE)).when(links).requireConfigured();
        error(request(Long.toString(roomId), ownerUser, "not-configured"), 503, "DEPENDENCY_UNAVAILABLE");
        assertThat(inviteCount()).isZero();
        assertThat(recordCount()).isZero();
    }

    @Test
    void secretChangeNeverReturnsAnInvalidReplacementForCachedLink() throws Exception {
        issue("secret-change");
        doReturn(TokenSecrets.random()).when(links).token(eq(roomId), eq(ownerMember), eq("secret-change"), any());
        error(request(Long.toString(roomId), ownerUser, "secret-change"), 503, "DEPENDENCY_UNAVAILABLE");
        assertThat(inviteCount()).isEqualTo(1);
        assertThat(recordCount()).isEqualTo(1);
    }

    @Test
    void replayAfterOwnerTransferIsForbiddenAndNewOwnerHasOwnScope() throws Exception {
        issue("ownership");
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.update("UPDATE room_members SET role = 'MEMBER' WHERE id = ?", ownerMember);
            jdbc.update("UPDATE room_members SET role = 'OWNER' WHERE id = ?", memberId);
            jdbc.update("UPDATE rooms SET owner_member_id = ? WHERE id = ?", memberId, roomId);
        });
        error(request(Long.toString(roomId), ownerUser, "ownership"), 403, "FORBIDDEN");
        request(Long.toString(roomId), memberUser, "ownership").andExpect(status().isCreated());
        assertThat(inviteCount()).isEqualTo(2);
    }

    @Test
    void replayAfterUserWithdrawalIsUnauthenticated() throws Exception {
        issue("withdrawn");
        jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", ownerUser);
        error(request(Long.toString(roomId), ownerUser, "withdrawn"), 401, "UNAUTHENTICATED");
        assertThat(inviteCount()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"member", "left", "outsider", "withdrawn", "missing-user", "other-room-owner", "missing-room"})
    void onlyActiveRoomOwnerCanIssue(String scenario) throws Exception {
        long user = memberUser;
        long room = roomId;
        int status = 403;
        String code = "FORBIDDEN";
        switch (scenario) {
            case "member" -> { }
            case "left" -> jdbc.update("UPDATE room_members SET status = 'LEFT' WHERE id = ?", memberId);
            case "outsider" -> user = user();
            case "withdrawn" -> {
                jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", user);
                status = 401; code = "UNAUTHENTICATED";
            }
            case "missing-user" -> { user = Long.MAX_VALUE; status = 401; code = "UNAUTHENTICATED"; }
            case "other-room-owner" -> { user = user(); room(user); }
            case "missing-room" -> { room = Long.MAX_VALUE; user = ownerUser; }
            default -> throw new AssertionError(scenario);
        }
        error(request(Long.toString(room), user, "denied"), status, code);
        assertThat(inviteCount()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "01", "+1", "abc", "1.5", " ", "9223372036854775808"})
    void invalidRoomIdIs400(String room) throws Exception {
        error(request(room, ownerUser, "invalid-id"), 400, "VALIDATION_ERROR");
        assertThat(inviteCount()).isZero();
    }

    @Test
    void keyIsRequiredAndValidated() throws Exception {
        error(mvc.perform(post(path()).header("Authorization", bearer(ownerUser))), 400, "VALIDATION_ERROR");
        for (String key : List.of("", " ", "x".repeat(101), "bad\tkey")) {
            error(request(Long.toString(roomId), ownerUser, key), 400, "VALIDATION_ERROR");
        }
        request(Long.toString(roomId), ownerUser, "x".repeat(100)).andExpect(status().isCreated());
        assertThat(inviteCount()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "null", "[]", "{\"expiresAt\":\"2099-01-01T00:00:00Z\"}", "text"})
    void endpointDoesNotAcceptRequestBody(String body) throws Exception {
        error(mvc.perform(post(path()).header("Authorization", bearer(ownerUser)).header("Idempotency-Key", "body")
                .contentType("application/json").content(body)), 400, "VALIDATION_ERROR");
        assertThat(inviteCount()).isZero();
    }

    @Test
    void identitySpoofingAndInvalidJwtNeverGrantOwnerAccess() throws Exception {
        error(mvc.perform(post(path()).header("Idempotency-Key", "spoof").header("X-User-Id", ownerUser)), 401, "UNAUTHENTICATED");
        error(mvc.perform(post(path()).header("Idempotency-Key", "spoof").header("Authorization", "Bearer invalid")), 401, "UNAUTHENTICATED");
        error(mvc.perform(post(path()).header("Idempotency-Key", "spoof").header("Authorization", bearer(memberUser))
                .header("X-User-Id", ownerUser).param("userId", Long.toString(ownerUser))), 403, "FORBIDDEN");
        assertThat(inviteCount()).isZero();
    }

    @Test
    void databaseRejectsMissingRoomDuplicateHashAndInvalidExpiry() throws Exception {
        JsonNode first = issue("constraints");
        String hash = TokenSecrets.hash(token(first));
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO room_invites(room_id, token_hash, expires_at, created_at, updated_at)
                VALUES (?, ?, now() + interval '7 day', now(), now())
                """, roomId, hash)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO room_invites(room_id, token_hash, expires_at, created_at, updated_at)
                VALUES (?, ?, now() + interval '7 day', now(), now())
                """, Long.MAX_VALUE, TokenSecrets.hash("missing-room"))).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO room_invites(room_id, token_hash, expires_at, created_at, updated_at)
                VALUES (?, ?, now(), now(), now())
                """, roomId, TokenSecrets.hash("invalid-expiry"))).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(inviteCount()).isEqualTo(1);
    }

    private JsonNode issue(String key) throws Exception {
        return json.readTree(request(Long.toString(roomId), ownerUser, key).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
    }
    private String token(JsonNode invite) {
        String path = URI.create(invite.get("url").asString()).getPath();
        return path.substring(path.lastIndexOf('/') + 1);
    }
    private int inviteCount() { return jdbc.queryForObject("SELECT count(*) FROM room_invites WHERE room_id = ?", Integer.class, roomId); }
    private int recordCount() { return jdbc.queryForObject("SELECT count(*) FROM idempotency_records WHERE scope = ?", Integer.class, scope()); }
    private String scope() { return idempotency.scope("member:" + ownerMember, "POST", path()); }
    private String path() { return "/api/v1/rooms/" + roomId + "/invites"; }
    private String bearer(long user) { return "Bearer " + tokens.issue(user).accessToken(); }
    private long user() { return users.signIn("room-invite-" + UUID.randomUUID(), "초대테스트"); }
    private long room(long user) {
        return Long.parseLong(creation.create(user, UUID.randomUUID().toString(), new RoomInput("초대 방",
                OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장별명", true, true)).body().id());
    }
    private ResultActions request(String room, long user, String key) throws Exception {
        return mvc.perform(post("/api/v1/rooms/{roomId}/invites", room).header("Authorization", bearer(user)).header("Idempotency-Key", key));
    }
    private ResultActions error(ResultActions result, int status, String code) throws Exception {
        var response = result.andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.fieldErrors").isArray()).andReturn().getResponse();
        JsonNode body = json.readTree(response.getContentAsString());
        assertThat(body.size()).isEqualTo(4);
        assertThat(body.get("requestId").asString()).isNotBlank().isEqualTo(response.getHeader("X-Request-Id"));
        return result;
    }
}
