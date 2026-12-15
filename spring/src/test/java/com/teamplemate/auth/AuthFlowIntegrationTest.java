package com.teamplemate.auth;

import com.teamplemate.auth.port.KakaoPort;
import com.teamplemate.auth.service.AuthSessionService;
import com.teamplemate.shared.error.AuthException;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.shared.security.TokenSecrets;
import com.teamplemate.user.service.UserService;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@org.springframework.context.annotation.Import(AuthFlowIntegrationTest.InternalProbe.class)
class AuthFlowIntegrationTest {
    private static final String ORIGIN = "https://app.example.test";
    private static final String REFRESH = "__Host-tm_refresh";
    private static final String STATE = "__Host-tm_state";
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired AuthSessionService sessions;
    @Autowired UserService users;
    @MockitoBean KakaoPort kakao;
    @MockitoBean com.teamplemate.file.port.ObjectStoragePort objectStorage;
    @MockitoSpyBean AccessTokens accessTokens;

    @org.springframework.test.context.DynamicPropertySource
    static void database(org.springframework.test.context.DynamicPropertyRegistry registry) {
        String url = System.getenv("TEST_DATABASE_URL");
        assertThat(url).as("Destructive tests require a dedicated database named oauth_test")
                .matches("jdbc:postgresql://[^/]+/oauth_test(?:[?].*)?");
        registry.add("spring.datasource.url", () -> url);
    }

    @BeforeEach void setup() {
        jdbc.execute("TRUNCATE auth_sessions, user_skills, users RESTART IDENTITY CASCADE");
        when(kakao.authorizeUrl(anyString())).thenAnswer(i -> "https://kauth.kakao.com/oauth/authorize?state=" + i.getArgument(0));
        when(kakao.exchange(anyString())).thenReturn(new KakaoPort.Identity("1234567890123456", "소현"));
    }

    private Cookie start() throws Exception {
        var response = mvc.perform(get("/api/v1/auth/kakao/authorize"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.authorizeUrl").isString())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse();
        return response.getCookie(STATE);
    }
    private MvcResult callback(Cookie state) throws Exception {
        return mvc.perform(get("/api/v1/auth/kakao/callback").cookie(state)
                .param("code", "test-code").param("state", state.getValue().split("[.]")[0])
                .param("redirect_uri", "https://evil.test").param("returnTo", "https://evil.test")).andReturn();
    }
    private Cookie login() throws Exception {
        var result = callback(start());
        assertThat(result.getResponse().getStatus()).isEqualTo(303);
        return result.getResponse().getCookie(REFRESH);
    }
    private String csrf(Cookie refresh) throws Exception {
        var result = mvc.perform(get("/api/v1/auth/csrf").cookie(refresh).header("Origin", ORIGIN))
                .andExpect(status().isOk()).andReturn();
        return json.readTree(result.getResponse().getContentAsString()).get("csrfToken").asString();
    }
    private MvcResult refresh(Cookie refresh, String csrf) throws Exception {
        return mvc.perform(post("/api/v1/auth/refresh").cookie(refresh)
                .header("Origin", ORIGIN).header("X-CSRF-Token", csrf)).andReturn();
    }
    private int count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class); }

    @Test void loginRefreshProfileLogoutFlowMatchesContract() throws Exception {
        Cookie state = start();
        assertThat(state.isHttpOnly()).isTrue();
        assertThat(state.getSecure()).isTrue();
        assertThat(state.getPath()).isEqualTo("/");
        assertThat(state.getDomain()).isNull();
        assertThat(state.getAttribute("SameSite")).isEqualTo("Lax");
        var callback = callback(state).getResponse();
        assertThat(callback.getStatus()).isEqualTo(303);
        assertThat(callback.getHeader("Location")).isEqualTo(ORIGIN + "/login/complete");
        assertThat(callback.getCookie(STATE).getMaxAge()).isZero();
        assertThat(callback.getHeaders(HttpHeaders.SET_COOKIE)).hasSize(2);
        Cookie original = callback.getCookie(REFRESH);
        assertThat(original).isNotNull();
        assertThat(original.isHttpOnly()).isTrue();
        assertThat(original.getSecure()).isTrue();
        assertThat(original.getDomain()).isNull();
        assertThat(original.getMaxAge()).isEqualTo(14 * 24 * 60 * 60);
        String stored = jdbc.queryForObject("SELECT refresh_token_hash FROM auth_sessions", String.class);
        assertThat(stored).isEqualTo(TokenSecrets.hash(original.getValue())).isNotEqualTo(original.getValue());
        String originalCsrf = csrf(original);
        var rotated = refresh(original, originalCsrf).getResponse();
        assertThat(rotated.getStatus()).isEqualTo(200);
        Cookie next = rotated.getCookie(REFRESH);
        assertThat(next.getValue()).isNotEqualTo(original.getValue());
        var token = json.readTree(rotated.getContentAsString());
        assertThat(token.get("tokenType").asString()).isEqualTo("Bearer");
        assertThat(token.get("expiresIn").asLong()).isEqualTo(900);
        String access = token.get("accessToken").asString();
        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + access))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value("1"))
                .andExpect(jsonPath("$.nickname").value("소현"))
                .andExpect(jsonPath("$.skills").isEmpty()).andExpect(jsonPath("$.notificationEnabled").value(true))
                .andExpect(jsonPath("$.kakaoSubject").doesNotExist());
        assertThat(refresh(original, originalCsrf).getResponse().getStatus()).isEqualTo(401);
        assertThat(refresh(next, originalCsrf).getResponse().getStatus()).isEqualTo(403);
        String nextCsrf = csrf(next);
        var loggedOut = mvc.perform(post("/api/v1/auth/logout").cookie(next).header("Origin", ORIGIN)
                        .header("X-CSRF-Token", nextCsrf)).andExpect(status().isNoContent()).andReturn().getResponse();
        assertThat(loggedOut.getContentAsString()).isEmpty();
        assertThat(loggedOut.getCookie(REFRESH).getMaxAge()).isZero();
        assertThat(loggedOut.getCookie(REFRESH).getPath()).isEqualTo(original.getPath());
        assertThat(refresh(next, nextCsrf).getResponse().getStatus()).isEqualTo(401);
        mvc.perform(get("/api/v1/auth/csrf").cookie(next).header("Origin", ORIGIN)).andExpect(status().isUnauthorized());
        // Access JWTs deliberately remain valid until their short expiry after logout.
        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + access)).andExpect(status().isOk());
    }

    @Test void invalidStateDoesNotContactKakaoAndClearsCookie() throws Exception {
        var response = mvc.perform(get("/api/v1/auth/kakao/callback").param("code", "secret-code").param("state", "bad"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_OAUTH_STATE"))
                .andExpect(jsonPath("$.requestId").isNotEmpty()).andExpect(jsonPath("$.fieldErrors").isArray())
                .andReturn().getResponse();
        assertThat(response.getCookie(STATE).getMaxAge()).isZero();
        verify(kakao, never()).exchange(anyString());
        assertThat(count("users")).isZero();
    }

    @Test void cancelledLoginAndProviderFailureDoNotCreateSession() throws Exception {
        Cookie state = start();
        mvc.perform(get("/api/v1/auth/kakao/callback").cookie(state).param("state", state.getValue().split("[.]")[0])
                        .param("error", "access_denied")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("KAKAO_LOGIN_CANCELLED"));
        verify(kakao, never()).exchange(anyString());
        when(kakao.exchange(anyString())).thenThrow(new AuthException(org.springframework.http.HttpStatus.BAD_GATEWAY,
                "KAKAO_LOGIN_FAILED", "카카오 로그인을 완료하지 못했습니다."));
        assertThat(callback(start()).getResponse().getStatus()).isEqualTo(502);
        assertThat(count("auth_sessions")).isZero();
    }

    @Test void missingOriginCsrfAndWrongSessionCsrfAreRejected() throws Exception {
        Cookie refresh = login();
        String csrf = csrf(refresh);
        mvc.perform(post("/api/v1/auth/refresh").cookie(refresh).header("X-CSRF-Token", csrf)).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/auth/refresh").cookie(refresh).header("Origin", ORIGIN)).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/auth/logout").cookie(refresh).header("Origin", ORIGIN)).andExpect(status().isForbidden());
        Cookie another = login();
        assertThat(refresh(another, csrf).getResponse().getStatus()).isEqualTo(403);
        mvc.perform(get("/api/v1/auth/csrf").cookie(refresh)).andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_sessions WHERE revoked_at IS NOT NULL", Integer.class)).isZero();
    }

    @Test void sameOriginBrowserCanReadCsrfWithoutOriginHeader() throws Exception {
        Cookie refresh = login();
        mvc.perform(get("/api/v1/auth/csrf").cookie(refresh).header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.csrfToken").isString());
        mvc.perform(get("/api/v1/auth/csrf").cookie(refresh).header("Referer", ORIGIN + "/login/complete"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/auth/csrf").cookie(refresh).header("Referer", "https://evil.test/page"))
                .andExpect(status().isForbidden());
    }

    @Test void kakaoLoginThenListsAndReadsCreatedRoom() throws Exception {
        Cookie refreshCookie = login();
        String access = json.readTree(refresh(refreshCookie, csrf(refreshCookie)).getResponse().getContentAsString())
                .get("accessToken").asString();
        var created = mvc.perform(post("/api/v1/rooms").header("Authorization", "Bearer " + access)
                        .header("Idempotency-Key", java.util.UUID.randomUUID().toString()).contentType("application/json")
                        .content("""
                                {"name":"목록 확인 방","deadlineAt":"2027-01-01T00:00:00Z",
                                 "nickname":"방장별명","shareSchedule":true,"acceptContributionNotice":true}
                                """))
                .andExpect(status().isCreated()).andReturn().getResponse();
        String roomId = json.readTree(created.getContentAsString()).get("id").asString();
        mvc.perform(get("/api/v1/rooms").header("Authorization", "Bearer " + access))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(roomId))
                .andExpect(jsonPath("$.nextCursor").value(org.hamcrest.Matchers.nullValue()));
        mvc.perform(get("/api/v1/rooms/" + roomId).header("Authorization", "Bearer " + access))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(roomId))
                .andExpect(jsonPath("$.progressPercent").value(0));
    }

    @Test void corsAllowsOnlyConfiguredOriginAndHeaders() throws Exception {
        mvc.perform(options("/api/v1/rooms").header("Origin", ORIGIN)
                        .header("Access-Control-Request-Method", "POST")
                        .header("Access-Control-Request-Headers", "Authorization,Content-Type,Idempotency-Key"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", ORIGIN))
                .andExpect(header().string("Access-Control-Allow-Headers",
                        org.hamcrest.Matchers.containsString("Idempotency-Key")));
        mvc.perform(options("/api/v1/auth/refresh").header("Origin", ORIGIN)
                        .header("Access-Control-Request-Method", "POST").header("Access-Control-Request-Headers", "X-CSRF-Token"))
                .andExpect(status().isOk()).andExpect(header().string("Access-Control-Allow-Origin", ORIGIN))
                .andExpect(header().string("Access-Control-Allow-Credentials", "true"));
        mvc.perform(options("/api/v1/auth/refresh").header("Origin", "https://evil.test")
                        .header("Access-Control-Request-Method", "POST"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mvc.perform(post("/api/v1/auth/refresh").header("Origin", "https://app.example.test.evil.test"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mvc.perform(options("/api/v1/auth/refresh").header("Origin", ORIGIN)
                        .header("Access-Control-Request-Method", "POST").header("Access-Control-Request-Headers", "X-Unknown"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test void kakaoLoginRefreshThenRoomCreationUsesAuthenticatedUser() throws Exception {
        Cookie refreshCookie = login();
        var tokenResponse = refresh(refreshCookie, csrf(refreshCookie)).getResponse();
        assertThat(tokenResponse.getStatus()).isEqualTo(200);
        String access = json.readTree(tokenResponse.getContentAsString()).get("accessToken").asString();
        String key = java.util.UUID.randomUUID().toString();
        String body = """
                {"name":"로그인 연동 방","deadlineAt":"2027-01-01T21:00:00+09:00",
                 "nickname":"방장별명","shareSchedule":true,"acceptContributionNotice":true}
                """;
        var created = mvc.perform(post("/api/v1/rooms").header("Authorization", "Bearer " + access)
                        .header("Idempotency-Key", key).contentType("application/json").content(body))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.version").value(1))
                .andReturn().getResponse();
        String roomId = json.readTree(created.getContentAsString()).get("id").asString();
        assertThat(jdbc.queryForObject("""
                SELECT u.kakao_subject FROM rooms r JOIN room_members m ON m.id = r.owner_member_id
                JOIN users u ON u.id = m.user_id WHERE r.id = ?
                """, String.class, Long.parseLong(roomId))).isEqualTo("1234567890123456");
        mvc.perform(post("/api/v1/rooms").header("Authorization", "Bearer " + access)
                        .header("Idempotency-Key", key).contentType("application/json").content(body))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.id").value(roomId));
        mvc.perform(get("/api/v1/rooms/" + roomId + "/tasks").header("Authorization", "Bearer " + access))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isArray());
    }

    @Test void kakaoLoginThenUploadsTimetableImageAndReplaysWithoutDuplicateObject() throws Exception {
        Cookie cookie = login();
        String access = json.readTree(refresh(cookie, csrf(cookie)).getResponse().getContentAsString())
                .get("accessToken").asString();
        String key = java.util.UUID.randomUUID().toString();
        byte[] png = com.teamplemate.file.TestImages.image("png");
        var file = new org.springframework.mock.web.MockMultipartFile("file", "시간표.png", "image/png", png);
        var first = mvc.perform(multipart("/api/v1/files").file(file).param("kind", "TIMETABLE")
                        .header("Authorization", "Bearer " + access).header("Idempotency-Key", key))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.kind").value("TIMETABLE"))
                .andExpect(jsonPath("$.state").value("UPLOADED")).andReturn().getResponse();
        var second = mvc.perform(multipart("/api/v1/files").file(file).param("kind", "TIMETABLE")
                        .header("Authorization", "Bearer " + access).header("Idempotency-Key", key))
                .andExpect(status().isCreated()).andReturn().getResponse();
        assertThat(json.readTree(second.getContentAsString())).isEqualTo(json.readTree(first.getContentAsString()));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM files", Integer.class)).isEqualTo(1);
        when(objectStorage.open(anyString())).thenAnswer(call -> new com.teamplemate.file.port.ObjectStoragePort.StoredObject(
                new java.io.ByteArrayInputStream(png), png.length));
        String fileId = json.readTree(first.getContentAsString()).get("id").asString();
        mvc.perform(get("/api/v1/files/" + fileId + "/content").header("Authorization", "Bearer " + access))
                .andExpect(status().isOk()).andExpect(content().contentType("application/octet-stream"))
                .andExpect(content().bytes(png)).andExpect(header().exists("Content-Disposition"));
        verify(objectStorage, times(1)).open(anyString());
        verify(objectStorage, times(1)).put(anyString(), eq("image/png"), any(byte[].class));
    }

    @Test void kakaoLoginThenIssuesAndRevokesRoomInvite() throws Exception {
        Cookie cookie = login();
        String access = json.readTree(refresh(cookie, csrf(cookie)).getResponse().getContentAsString())
                .get("accessToken").asString();
        var created = mvc.perform(post("/api/v1/rooms").header("Authorization", "Bearer " + access)
                        .header("Idempotency-Key", java.util.UUID.randomUUID().toString()).contentType("application/json")
                        .content("""
                                {"name":"초대 폐기 방","deadlineAt":"2027-01-01T00:00:00Z",
                                 "nickname":"방장별명","shareSchedule":true,"acceptContributionNotice":true}
                                """))
                .andExpect(status().isCreated()).andReturn().getResponse();
        String roomId = json.readTree(created.getContentAsString()).get("id").asString();
        var invite = mvc.perform(post("/api/v1/rooms/" + roomId + "/invites").header("Authorization", "Bearer " + access)
                        .header("Idempotency-Key", java.util.UUID.randomUUID().toString()))
                .andExpect(status().isCreated()).andReturn().getResponse();
        String inviteId = json.readTree(invite.getContentAsString()).get("id").asString();
        String invitePath = java.net.URI.create(json.readTree(invite.getContentAsString()).get("url").asString()).getPath();
        String token = invitePath.substring(invitePath.lastIndexOf('/') + 1);
        mvc.perform(get("/api/v1/invites/" + token)).andExpect(status().isOk())
                .andExpect(jsonPath("$.roomName").value("초대 폐기 방"))
                .andExpect(jsonPath("$.contributionNotice").value("방에서의 협업 활동이 기여 기록으로 남습니다."));
        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(delete("/api/v1/rooms/" + roomId + "/invites/" + inviteId)
                            .header("Authorization", "Bearer " + access).header("Origin", ORIGIN))
                    .andExpect(status().isNoContent()).andExpect(content().string(""));
        }
        mvc.perform(get("/api/v1/invites/" + token)).andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("INVITE_EXPIRED"));
        assertThat(jdbc.queryForObject("SELECT revoked_at IS NOT NULL FROM room_invites WHERE id = ?", Boolean.class,
                Long.parseLong(inviteId))).isTrue();
    }

    @Test void kakaoLoginThenIssuesAndReplaysRoomInvite() throws Exception {
        Cookie refreshCookie = login();
        String access = json.readTree(refresh(refreshCookie, csrf(refreshCookie)).getResponse().getContentAsString())
                .get("accessToken").asString();
        var created = mvc.perform(post("/api/v1/rooms").header("Authorization", "Bearer " + access)
                        .header("Idempotency-Key", java.util.UUID.randomUUID().toString()).contentType("application/json")
                        .content("""
                                {"name":"초대 발급 방","deadlineAt":"2027-01-01T00:00:00Z",
                                 "nickname":"방장별명","shareSchedule":true,"acceptContributionNotice":true}
                                """))
                .andExpect(status().isCreated()).andReturn().getResponse();
        String roomId = json.readTree(created.getContentAsString()).get("id").asString();
        String key = java.util.UUID.randomUUID().toString();
        var first = mvc.perform(post("/api/v1/rooms/" + roomId + "/invites").header("Authorization", "Bearer " + access)
                        .header("Idempotency-Key", key))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.id").isString())
                .andExpect(jsonPath("$.url").isString()).andExpect(jsonPath("$.expiresAt").isString())
                .andReturn().getResponse();
        var second = mvc.perform(post("/api/v1/rooms/" + roomId + "/invites").header("Authorization", "Bearer " + access)
                        .header("Idempotency-Key", key)).andExpect(status().isCreated()).andReturn().getResponse();
        assertThat(json.readTree(second.getContentAsString())).isEqualTo(json.readTree(first.getContentAsString()));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_invites WHERE room_id = ?", Integer.class, Long.parseLong(roomId)))
                .isEqualTo(1);
    }

    @Test void kakaoLoginThenListsRoomMembers() throws Exception {
        Cookie refreshCookie = login();
        String access = json.readTree(refresh(refreshCookie, csrf(refreshCookie)).getResponse().getContentAsString())
                .get("accessToken").asString();
        var created = mvc.perform(post("/api/v1/rooms").header("Authorization", "Bearer " + access)
                        .header("Idempotency-Key", java.util.UUID.randomUUID().toString()).contentType("application/json")
                        .content("""
                                {"name":"팀원 목록 방","deadlineAt":"2027-01-01T00:00:00Z",
                                 "nickname":"방장별명","shareSchedule":true,"acceptContributionNotice":true}
                                """))
                .andExpect(status().isCreated()).andReturn().getResponse();
        String roomId = json.readTree(created.getContentAsString()).get("id").asString();
        String memberId = jdbc.queryForObject("SELECT owner_member_id::text FROM rooms WHERE id = ?",
                String.class, Long.parseLong(roomId));
        mvc.perform(get("/api/v1/rooms/" + roomId + "/members").header("Authorization", "Bearer " + access))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(memberId))
                .andExpect(jsonPath("$[0].nickname").value("방장별명"))
                .andExpect(jsonPath("$[0].role").value("OWNER"))
                .andExpect(jsonPath("$[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$[0].skills").isArray());
    }

    @Test void kakaoLoginThenRenamesOnlyOwnRoomNickname() throws Exception {
        Cookie refreshCookie = login();
        String access = json.readTree(refresh(refreshCookie, csrf(refreshCookie)).getResponse().getContentAsString())
                .get("accessToken").asString();
        var created = mvc.perform(post("/api/v1/rooms").header("Authorization", "Bearer " + access)
                        .header("Idempotency-Key", java.util.UUID.randomUUID().toString()).contentType("application/json")
                        .content("""
                                {"name":"닉네임 변경 방","deadlineAt":"2027-01-01T00:00:00Z",
                                 "nickname":"방장별명","shareSchedule":true,"acceptContributionNotice":true}
                                """))
                .andExpect(status().isCreated()).andReturn().getResponse();
        String roomId = json.readTree(created.getContentAsString()).get("id").asString();
        String memberId = jdbc.queryForObject("SELECT owner_member_id::text FROM rooms WHERE id = ?",
                String.class, Long.parseLong(roomId));
        mvc.perform(patch("/api/v1/rooms/" + roomId + "/members/me").header("Authorization", "Bearer " + access)
                        .contentType("application/json").content("{\"nickname\":\"바꾼이름\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(memberId))
                .andExpect(jsonPath("$.nickname").value("바꾼이름"))
                .andExpect(jsonPath("$.role").value("OWNER"))
                .andExpect(jsonPath("$.status").value("ACTIVE")).andExpect(jsonPath("$.skills").isEmpty());
        mvc.perform(get("/api/v1/rooms/" + roomId + "/members").header("Authorization", "Bearer " + access))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].nickname").value("바꾼이름"));
        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + access))
                .andExpect(status().isOk()).andExpect(jsonPath("$.nickname").value("소현"));
    }

    @Test void authenticationErrorsUseCommonBodyAndNoStore() throws Exception {
        mvc.perform(get("/api/v1/users/me")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"))
                .andExpect(jsonPath("$.requestId").isNotEmpty()).andExpect(jsonPath("$.fieldErrors").isArray())
                .andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer invalid"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        mvc.perform(post("/api/v1/auth/refresh").header("Origin", ORIGIN))
                .andExpect(status().isUnauthorized());
    }

    @org.springframework.web.bind.annotation.RestController
    static class InternalProbe {
        @org.springframework.web.bind.annotation.GetMapping("/internal/v1/auth-security-probe")
        public String probe() { return "ok"; }
    }

    @Test void internalServiceTokenIsHandledByExistingFilterInsteadOfJwt() throws Exception {
        mvc.perform(get("/internal/v1/auth-security-probe")).andExpect(status().isUnauthorized());
        mvc.perform(get("/internal/v1/auth-security-probe")
                        .header("Authorization", "Bearer auth-integration-internal-test-token"))
                .andExpect(status().isOk()).andExpect(content().string("ok"));
        Cookie refresh = login();
        var token = json.readTree(refresh(refresh, csrf(refresh)).getResponse().getContentAsString()).get("accessToken").asString();
        mvc.perform(get("/internal/v1/auth-security-probe").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @Test void duplicateRefreshCookiesAreRejected() throws Exception {
        Cookie refresh = login();
        mvc.perform(get("/api/v1/auth/csrf").cookie(refresh, new Cookie(REFRESH, TokenSecrets.random()))
                        .header("Origin", ORIGIN)).andExpect(status().isUnauthorized());
    }

    @Test void expiredRefreshIsRejected() throws Exception {
        Cookie refresh = login();
        String csrf = csrf(refresh);
        jdbc.update("UPDATE auth_sessions SET created_at = now() - interval '2 days', expires_at = now() - interval '1 day'");
        assertThat(refresh(refresh, csrf).getResponse().getStatus()).isEqualTo(401);
        mvc.perform(get("/api/v1/auth/csrf").cookie(refresh).header("Origin", ORIGIN)).andExpect(status().isUnauthorized());
    }

    @Test void existingUserKeepsEditedProfileAndMissingNicknameGetsDefault() throws Exception {
        login();
        jdbc.update("UPDATE users SET nickname = '수정이름', notification_enabled = false");
        jdbc.update("INSERT INTO user_skills(user_id, skill_key) VALUES (1, 'SPRING'), (1, 'FIGMA')");
        login();
        assertThat(count("users")).isEqualTo(1);
        assertThat(users.profile(1).nickname()).isEqualTo("수정이름");
        assertThat(users.profile(1).notificationEnabled()).isFalse();
        assertThat(users.profile(1).skills()).containsExactly("FIGMA", "SPRING");
        when(kakao.exchange(anyString())).thenReturn(new KakaoPort.Identity("42", null));
        login();
        long newId = jdbc.queryForObject("SELECT id FROM users WHERE kakao_subject = ?", Long.class, "42");
        assertThat(users.profile(newId).nickname()).isEqualTo("카카오사용자");
    }

    @Test void withdrawnUserCannotSignInRefreshOrReadProfile() throws Exception {
        Cookie refresh = login();
        String csrf = csrf(refresh);
        String access = accessTokens.issue(1).accessToken();
        jdbc.update("UPDATE users SET status = 'WITHDRAWN'");
        assertThat(callback(start()).getResponse().getStatus()).isEqualTo(401);
        assertThat(refresh(refresh, csrf).getResponse().getStatus()).isEqualTo(401);
        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + access)).andExpect(status().isUnauthorized());
    }

    @Test void concurrentRefreshSucceedsOnlyOnce() throws Exception {
        Cookie refresh = login();
        String csrf = csrf(refresh);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var gate = new CountDownLatch(1);
            Callable<Boolean> call = () -> {
                gate.await();
                try { sessions.refresh(refresh.getValue(), csrf, ORIGIN); return true; }
                catch (AuthException e) { assertThat(e.status().value()).isEqualTo(401); return false; }
            };
            var a = executor.submit(call); var b = executor.submit(call); gate.countDown();
            assertThat(List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        assertThat(count("auth_sessions")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_sessions WHERE revoked_at IS NULL", Integer.class)).isEqualTo(1);
    }

    @Test void concurrentFirstLoginCreatesOnlyOneUser() throws Exception {
        try (var executor = Executors.newFixedThreadPool(2)) {
            var gate = new CountDownLatch(1);
            Callable<String> call = () -> { gate.await(); return sessions.login("concurrent", "신규사용자"); };
            var a = executor.submit(call); var b = executor.submit(call); gate.countDown();
            assertThat(a.get(10, TimeUnit.SECONDS)).isNotEqualTo(b.get(10, TimeUnit.SECONDS));
        }
        assertThat(count("users")).isEqualTo(1);
        assertThat(count("auth_sessions")).isEqualTo(2);
    }

    @Test void refreshFailureRollsBackRevocationAndNewSession() throws Exception {
        Cookie refresh = login();
        String csrf = csrf(refresh);
        doThrow(new IllegalStateException("test issuance failure")).when(accessTokens).issue(anyLong());
        assertThatThrownBy(() -> sessions.refresh(refresh.getValue(), csrf, ORIGIN)).isInstanceOf(IllegalStateException.class);
        assertThat(count("auth_sessions")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT revoked_at IS NULL FROM auth_sessions", Boolean.class)).isTrue();
        doCallRealMethod().when(accessTokens).issue(anyLong());
        assertThat(sessions.refresh(refresh.getValue(), csrf, ORIGIN).token().accessToken()).isNotBlank();
    }
}
