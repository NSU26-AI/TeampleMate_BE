package com.teamplemate.room;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.repository.RoomInviteRepository;
import com.teamplemate.room.repository.RoomMemberRepository;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.shared.security.TokenSecrets;
import com.teamplemate.user.service.UserService;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestConfig.class)
class RoomJoinApiTest {
    private static final String PATH = "/api/v1/room-memberships";
    private static final String BODY = """
            {"token":"%s","nickname":"팀원별명","shareSchedule":true,"acceptContributionNotice":true}
            """;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService creation;
    @Autowired RoomInviteRepository invites;
    @Autowired IdempotencyService idempotency;
    @Autowired PlatformTransactionManager transactions;
    @MockitoSpyBean RoomMemberRepository members;
    @MockitoSpyBean Clock clock;
    private long owner;
    private long guest;
    private long other;
    private long room;
    private long invite;
    private String token;

    @BeforeEach
    void setup() {
        owner = user(); guest = user(); other = user();
        room = Long.parseLong(creation.create(owner, key(), new RoomInput("초대 입장 방",
                OffsetDateTime.now(ZoneOffset.UTC).plusDays(10), "Asia/Seoul", "방장별명", true, true)).body().id());
        token = TokenSecrets.random();
        invite = invite(token);
    }

    @Test
    void joinsOnceRecordsConsentAndReturnsTheRoomOnReplayOrAnotherKey() throws Exception {
        confirmed(guest, 1, "CONFIRMED");
        String key = key();
        Instant before = Instant.now();
        String first = join(guest, key, BODY.formatted(token)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(Long.toString(room)))
                .andExpect(jsonPath("$.name").value("초대 입장 방"))
                .andExpect(jsonPath("$.phase").value("PLANNING"))
                .andExpect(jsonPath("$.progressPercent").value(0))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().exists("X-Request-Id")).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(first).size()).isEqualTo(11);
        assertThat(first).doesNotContain(token, "tokenHash", "nickname", "userId");
        var row = jdbc.queryForMap("SELECT * FROM room_members WHERE room_id = ? AND user_id = ?", room, guest);
        assertThat(row.get("nickname")).isEqualTo("팀원별명");
        assertThat(row.get("role")).isEqualTo("MEMBER");
        assertThat(row.get("status")).isEqualTo("ACTIVE");
        assertThat(row.get("schedule_consent_at")).isEqualTo(row.get("contribution_notice_at"))
                .isEqualTo(row.get("joined_at"));
        assertThat(((java.sql.Timestamp) row.get("joined_at")).toInstant()).isBetween(before.minusMillis(1), Instant.now());
        String replay = join(guest, key, BODY.formatted(token)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        assertThat(replay).isEqualTo(first);
        join(guest, key(), BODY.formatted(token).replace("팀원별명", "다른별명"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(Long.toString(room)));
        assertThat(jdbc.queryForMap("SELECT * FROM room_members WHERE room_id = ? AND user_id = ?", room, guest)).isEqualTo(row);
        error(join(guest, key, BODY.formatted(token).replace("팀원별명", "다른별명")), 409, "IDEMPOTENCY_KEY_REUSED");
        mvc.perform(get("/api/v1/rooms/" + room).header("Authorization", bearer(guest)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(Long.toString(room)));
        mvc.perform(get("/api/v1/rooms").header("Authorization", bearer(guest)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(Long.toString(room)));
    }

    @Test
    void existingActiveOwnerGets200WithoutATimetableOrChangingConsent() throws Exception {
        var before = jdbc.queryForMap("SELECT * FROM room_members WHERE room_id = ? AND user_id = ?", room, owner);
        join(owner, key(), BODY.formatted(token)).andExpect(status().isOk());
        assertThat(jdbc.queryForMap("SELECT * FROM room_members WHERE room_id = ? AND user_id = ?", room, owner)).isEqualTo(before);
    }

    @Test
    void onlyOwnConfirmedTimetableAllowsNewMembership() throws Exception {
        confirmed(guest, 1, "DRAFT"); confirmed(guest, 2, "ARCHIVED"); confirmed(other, 1, "CONFIRMED");
        error(join(guest, key(), BODY.formatted(token)), 409, "TIMETABLE_REQUIRED");
        assertThat(memberCount(guest)).isZero();
        confirmed(guest, 3, "CONFIRMED");
        join(guest, key(), BODY.formatted(token)).andExpect(status().isCreated());
        assertThat(memberCount(guest)).isEqualTo(1);
    }

    @Test
    void invalidExpiredRevokedAndReplayedRevokedInvitesAreRejected() throws Exception {
        confirmed(guest, 1, "CONFIRMED");
        error(join(guest, key(), BODY.formatted("short")), 404, "RESOURCE_NOT_FOUND");
        error(join(guest, key(), BODY.formatted(TokenSecrets.random())), 404, "RESOURCE_NOT_FOUND");
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        doReturn(now).when(clock).instant();
        jdbc.update("UPDATE room_invites SET created_at = ?, expires_at = ? WHERE id = ?",
                java.sql.Timestamp.from(now.minusSeconds(60)), java.sql.Timestamp.from(now), invite);
        error(join(guest, key(), BODY.formatted(token)), 410, "INVITE_EXPIRED");
        jdbc.update("UPDATE room_invites SET expires_at = ?, revoked_at = ? WHERE id = ?",
                java.sql.Timestamp.from(now.plusSeconds(60)), java.sql.Timestamp.from(now), invite);
        error(join(guest, key(), BODY.formatted(token)), 410, "INVITE_EXPIRED");
        jdbc.update("UPDATE room_invites SET revoked_at = NULL WHERE id = ?", invite);
        String key = key();
        join(guest, key, BODY.formatted(token)).andExpect(status().isCreated());
        jdbc.update("UPDATE room_invites SET revoked_at = ? WHERE id = ?", java.sql.Timestamp.from(now), invite);
        error(join(guest, key, BODY.formatted(token)), 410, "INVITE_EXPIRED");
        error(join(guest, key(), BODY.formatted(token)), 410, "INVITE_EXPIRED");
        assertThat(memberCount(guest)).isEqualTo(1);
    }

    @Test
    void nicknameIsUniqueEvenForLeftMembersAndRejoinReusesMembership() throws Exception {
        confirmed(guest, 1, "CONFIRMED"); confirmed(other, 1, "CONFIRMED");
        long existing = member(other, "예약별명", "LEFT");
        error(join(guest, key(), BODY.formatted(token).replace("팀원별명", "예약별명")), 409, "NICKNAME_TAKEN");
        assertThat(memberCount(guest)).isZero();
        var before = jdbc.queryForMap("SELECT * FROM room_members WHERE id = ?", existing);
        join(other, key(), BODY.formatted(token).replace("팀원별명", "예약별명")).andExpect(status().isCreated());
        var after = jdbc.queryForMap("SELECT * FROM room_members WHERE id = ?", existing);
        assertThat(after.get("status")).isEqualTo("ACTIVE");
        assertThat(after.get("role")).isEqualTo("MEMBER");
        assertThat(after.get("joined_at")).isEqualTo(before.get("joined_at"));
        assertThat(((java.sql.Timestamp) after.get("schedule_consent_at")).toInstant())
                .isAfter(((java.sql.Timestamp) before.get("schedule_consent_at")).toInstant());
        assertThat(after.get("schedule_consent_at")).isEqualTo(after.get("contribution_notice_at"));
        assertThat(memberCount(other)).isEqualTo(1);
    }

    @Test
    void cachedResponseCannotExposeRoomAfterLeavingOrAccountWithdrawal() throws Exception {
        confirmed(guest, 1, "CONFIRMED");
        String key = key();
        join(guest, key, BODY.formatted(token)).andExpect(status().isCreated());
        jdbc.update("UPDATE room_members SET status = 'LEFT' WHERE room_id = ? AND user_id = ?", room, guest);
        error(join(guest, key, BODY.formatted(token)), 403, "FORBIDDEN");
        jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", guest);
        error(join(guest, key, BODY.formatted(token)), 401, "UNAUTHENTICATED");
    }

    @Test
    void authenticationHeadersAndCorsAreEnforced() throws Exception {
        error(mvc.perform(post(PATH).contentType("application/json").content(BODY.formatted(token))), 401, "UNAUTHENTICATED");
        error(mvc.perform(post(PATH).header("Authorization", "Bearer invalid").contentType("application/json")
                .content(BODY.formatted(token))), 401, "UNAUTHENTICATED");
        error(mvc.perform(post(PATH).header("Authorization", bearer(guest)).contentType("application/json")
                .content(BODY.formatted(token))), 400, "VALIDATION_ERROR");
        error(join(guest, " ", BODY.formatted(token)), 400, "VALIDATION_ERROR");
        error(join(guest, "a".repeat(101), BODY.formatted(token)), 400, "VALIDATION_ERROR");
        mvc.perform(options(PATH).header("Origin", "https://app.example.test")
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "Authorization,Content-Type,Idempotency-Key"))
                .andExpect(status().isOk()).andExpect(header().string("Access-Control-Allow-Origin", "https://app.example.test"));
        mvc.perform(options(PATH).header("Origin", "https://evil.example")
                .header("Access-Control-Request-Method", "POST")).andExpect(status().isForbidden());
        assertThat(memberCount(guest)).isZero();
    }

    @ParameterizedTest
    @MethodSource("invalidBodies")
    void rejectsInvalidFieldsAndNeverJoins(String input) throws Exception {
        confirmed(guest, 1, "CONFIRMED");
        error(join(guest, key(), input.replace("TOKEN", token)), 400, "VALIDATION_ERROR");
        assertThat(memberCount(guest)).isZero();
    }

    static Stream<String> invalidBodies() {
        String valid = BODY.formatted("TOKEN").strip();
        return Stream.of("null", "[]", "{}", "{", valid + " {}",
                valid.replace("\"token\":\"TOKEN\",", ""), valid.replace("\"TOKEN\"", "null"),
                valid.replace("\"TOKEN\"", "1"), valid.replace("\"팀원별명\"", "null"),
                valid.replace("팀원별명", " "), valid.replace("팀원별명", "가"), valid.replace("팀원별명", "가".repeat(11)),
                valid.replace("\"shareSchedule\":true", "\"shareSchedule\":false"),
                valid.replace("\"shareSchedule\":true", "\"shareSchedule\":\"true\""),
                valid.replace("\"shareSchedule\":true,", ""),
                valid.replace("\"acceptContributionNotice\":true", "\"acceptContributionNotice\":false"),
                valid.replace("\"acceptContributionNotice\":true", "\"acceptContributionNotice\":null"),
                valid.replace("\"acceptContributionNotice\":true", "\"acceptContributionNotice\":true,\"userId\":1"),
                valid.replace("\"token\":", "\"token\":\"TOKEN\",\"token\":"));
    }

    @Test
    void differentKeysAndInvitesSerializeToOneMembership() throws Exception {
        confirmed(guest, 1, "CONFIRMED");
        String second = TokenSecrets.random(); invite(second);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var gate = new CountDownLatch(1);
            var a = pool.submit(() -> { gate.await(); return join(guest, key(), BODY.formatted(token)).andReturn().getResponse().getStatus(); });
            var b = pool.submit(() -> { gate.await(); return join(guest, key(), BODY.formatted(second)).andReturn().getResponse().getStatus(); });
            gate.countDown();
            assertThat(java.util.List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(201, 200);
        }
        assertThat(memberCount(guest)).isEqualTo(1);
    }

    @Test
    void concurrentUsersCannotClaimTheSameNickname() throws Exception {
        confirmed(guest, 1, "CONFIRMED"); confirmed(other, 1, "CONFIRMED");
        try (var pool = Executors.newFixedThreadPool(2)) {
            var gate = new CountDownLatch(1);
            var a = pool.submit(() -> { gate.await(); return join(guest, key(), BODY.formatted(token)).andReturn().getResponse().getStatus(); });
            var b = pool.submit(() -> { gate.await(); return join(other, key(), BODY.formatted(token)).andReturn().getResponse().getStatus(); });
            gate.countDown();
            assertThat(java.util.List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(201, 409);
        }
        assertThat(memberCount(guest) + memberCount(other)).isEqualTo(1);
    }

    @Test
    void revocationHoldingTheInviteLockPreventsAConcurrentJoin() throws Exception {
        confirmed(guest, 1, "CONFIRMED");
        try (var pool = Executors.newSingleThreadExecutor()) {
            var started = new CountDownLatch(1);
            var future = new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<Integer>>();
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                var locked = invites.findLockedByTokenHash(TokenSecrets.hash(token)).orElseThrow();
                future.set(pool.submit(() -> {
                    started.countDown();
                    return join(guest, key(), BODY.formatted(token)).andReturn().getResponse().getStatus();
                }));
                try { assertThat(started.await(5, TimeUnit.SECONDS)).isTrue(); }
                catch (InterruptedException ex) { throw new IllegalStateException(ex); }
                locked.revoke(Instant.now());
            });
            assertThat(future.get().get(10, TimeUnit.SECONDS)).isEqualTo(410);
        }
        assertThat(memberCount(guest)).isZero();
    }

    @Test
    void failedMembershipSaveRollsBackIdempotencyAndCanBeRetried() throws Exception {
        confirmed(guest, 1, "CONFIRMED");
        String key = key();
        doThrow(new IllegalStateException("private database detail")).when(members).flush();
        try {
            String error = error(join(guest, key, BODY.formatted(token)), 500, "INTERNAL_ERROR");
            assertThat(error).doesNotContain("private database detail", token);
        } finally { reset(members); }
        assertThat(memberCount(guest)).isZero();
        String scope = idempotency.scope("user:" + guest, "POST", PATH);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_records WHERE scope = ? AND request_key = ?",
                Integer.class, scope, key)).isZero();
        join(guest, key, BODY.formatted(token)).andExpect(status().isCreated());
    }

    private long user() { return users.signIn("join-" + UUID.randomUUID(), "사용자이름"); }
    private String key() { return UUID.randomUUID().toString(); }
    private String bearer(long user) { return "Bearer " + tokens.issue(user).accessToken(); }
    private void confirmed(long user, int version, String state) {
        jdbc.update("INSERT INTO timetables(user_id, version, state, created_at, updated_at) VALUES (?, ?, ?, now(), now())",
                user, version, state);
    }
    private long invite(String value) {
        return jdbc.queryForObject("""
                INSERT INTO room_invites(room_id, token_hash, expires_at, created_at, updated_at)
                VALUES (?, ?, now() + interval '7 days', now(), now()) RETURNING id
                """, Long.class, room, TokenSecrets.hash(value));
    }
    private long member(long user, String nickname, String state) {
        return jdbc.queryForObject("""
                INSERT INTO room_members(room_id, user_id, nickname, role, status, schedule_consent_at,
                    contribution_notice_at, joined_at, created_at, updated_at)
                VALUES (?, ?, ?, 'MEMBER', ?, now() - interval '1 day', now() - interval '1 day',
                    now() - interval '1 day', now() - interval '1 day', now()) RETURNING id
                """, Long.class, room, user, nickname, state);
    }
    private int memberCount(long user) {
        return jdbc.queryForObject("SELECT count(*) FROM room_members WHERE room_id = ? AND user_id = ?", Integer.class, room, user);
    }
    private ResultActions join(long user, String key, String input) throws Exception {
        return mvc.perform(post(PATH).header("Authorization", bearer(user)).header("Idempotency-Key", key)
                .contentType("application/json").content(input));
    }
    private String error(ResultActions result, int status, String code) throws Exception {
        return result.andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.requestId").isString()).andExpect(jsonPath("$.fieldErrors").isArray())
                .andReturn().getResponse().getContentAsString();
    }
}
