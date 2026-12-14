package com.teamplemate.room;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.port.CurrentMemberAdapter;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.port.CurrentMemberPort;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestConfig.class)
class RoomAccessApiTest {
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService creation;
    @Autowired CurrentMemberPort currentMember;
    @Autowired JwtDecoder decoder;
    @Autowired ApplicationContext context;
    private long roomId;
    private long ownerUser;
    private long ownerMember;
    private long memberUser;
    private long memberId;

    @BeforeEach
    void setup() {
        ownerUser = user();
        roomId = createRoom(ownerUser);
        ownerMember = jdbc.queryForObject("SELECT owner_member_id FROM rooms WHERE id = ?", Long.class, roomId);
        memberUser = user();
        memberId = jdbc.queryForObject("""
                INSERT INTO room_members(room_id, user_id, nickname, role, status, schedule_consent_at,
                    contribution_notice_at, joined_at, created_at, updated_at)
                VALUES (?, ?, '일반멤버', 'MEMBER', 'ACTIVE', now(), now(), now(), now(), now()) RETURNING id
                """, Long.class, roomId, memberUser);
    }

    @AfterEach
    void clearContext() { SecurityContextHolder.clearContext(); }

    @Test
    void exactlyOneProductionCurrentMemberAdapterIsRegistered() {
        assertThat(context.getBeansOfType(CurrentMemberPort.class)).hasSize(1);
        assertThat(currentMember).isInstanceOf(CurrentMemberAdapter.class);
    }

    @Test
    void returnsOwnerAndOrdinaryMemberWithTheirRoomMemberIds() {
        authenticate(ownerUser);
        assertThat(currentMember.require(roomId)).isEqualTo(new CurrentMemberPort.CurrentMember(ownerMember, true));
        authenticate(memberUser);
        assertThat(currentMember.require(roomId)).isEqualTo(new CurrentMemberPort.CurrentMember(memberId, false));
    }

    @Test
    void realJwtOwnerCanCreateAndQueryBTask() throws Exception {
        JsonNode task = createTask(ownerUser);
        send(get(taskPath() + "/" + task.get("id").asString()), ownerUser)
                .andExpect(status().isOk()).andExpect(jsonPath("$.title").value("권한 확인 업무"));
        send(get(taskPath()), ownerUser).andExpect(status().isOk()).andExpect(jsonPath("$.items").isArray());
        assertThat(jdbc.queryForObject("SELECT actor_member_id FROM task_events WHERE task_id = ? ORDER BY id LIMIT 1",
                Long.class, Long.parseLong(task.get("id").asString()))).isEqualTo(ownerMember);
    }

    @Test
    void ordinaryMemberCanCreateAndReadButCannotEditUnassignedTask() throws Exception {
        JsonNode task = createTask(memberUser);
        String path = taskPath() + "/" + task.get("id").asString();
        send(get(path), memberUser).andExpect(status().isOk());
        error(send(patch(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(
                Map.of("version", task.get("version").asInt(), "title", "권한 없는 수정"))), memberUser), 403, "FORBIDDEN");
        assertThat(jdbc.queryForObject("SELECT actor_member_id FROM task_events WHERE task_id = ? ORDER BY id LIMIT 1",
                Long.class, Long.parseLong(task.get("id").asString()))).isEqualTo(memberId);
    }

    @Test
    void ownerCanEditTaskCreatedByAnotherMemberFromAllowedBrowserOrigin() throws Exception {
        JsonNode task = createTask(memberUser);
        send(patch(taskPath() + "/" + task.get("id").asString())
                .header("Origin", "https://app.example.test").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("version", task.get("version").asInt(), "title", "방장 수정"))), ownerUser)
                .andExpect(status().isOk()).andExpect(jsonPath("$.title").value("방장 수정"))
                .andExpect(header().string("Access-Control-Allow-Origin", "https://app.example.test"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"outsider", "left", "withdrawn", "missing"})
    void accessRejectionUsesCommonBErrorResponse(String scenario) throws Exception {
        long user = memberUser;
        int status = 403;
        String code = "FORBIDDEN";
        switch (scenario) {
            case "outsider" -> user = user();
            case "left" -> jdbc.update("UPDATE room_members SET status = 'LEFT' WHERE id = ?", memberId);
            case "withdrawn" -> {
                jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", memberUser);
                status = 401;
                code = "UNAUTHENTICATED";
            }
            case "missing" -> {
                user = Long.MAX_VALUE;
                status = 401;
                code = "UNAUTHENTICATED";
            }
            default -> throw new AssertionError(scenario);
        }
        error(send(get(taskPath()), user), status, code);
    }

    @Test
    void membershipInAnotherRoomDoesNotGrantAccessAndMissingRoomIs403() throws Exception {
        long anotherRoom = createRoom(ownerUser);
        error(send(get("/api/v1/rooms/" + anotherRoom + "/tasks"), memberUser), 403, "FORBIDDEN");
        error(send(get("/api/v1/rooms/" + Long.MAX_VALUE + "/tasks"), ownerUser), 403, "FORBIDDEN");
    }

    @Test
    void cannotSpoofIdentityWithHeadersAndInvalidTokenIs401() throws Exception {
        error(mvc.perform(get(taskPath()).header("X-User-Id", ownerUser)), 401, "UNAUTHENTICATED");
        error(mvc.perform(get(taskPath()).header("Authorization", "Bearer invalid")), 401, "UNAUTHENTICATED");
        error(send(get(taskPath()).header("X-User-Id", ownerUser), user()), 403, "FORBIDDEN");
    }

    @Test
    void membershipStatusIsRecheckedForEveryRequestUsingSameJwt() throws Exception {
        String token = tokens.issue(memberUser).accessToken();
        mvc.perform(get(taskPath()).header("Authorization", "Bearer " + token)).andExpect(status().isOk());
        jdbc.update("UPDATE room_members SET status = 'LEFT' WHERE id = ?", memberId);
        error(mvc.perform(get(taskPath()).header("Authorization", "Bearer " + token)), 403, "FORBIDDEN");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PATCH", "PUT"})
    void browserPreflightAllowsExistingBMutationMethods(String method) throws Exception {
        mvc.perform(options(taskPath() + "/1").header("Origin", "https://app.example.test")
                        .header("Access-Control-Request-Method", method)
                        .header("Access-Control-Request-Headers", "Authorization,Content-Type"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Methods", org.hamcrest.Matchers.containsString(method)))
                .andExpect(header().string("Access-Control-Allow-Origin", "https://app.example.test"));
    }

    private long user() { return users.signIn("room-access-" + UUID.randomUUID(), "테스트"); }

    private long createRoom(long userId) {
        return Long.parseLong(creation.create(userId, UUID.randomUUID().toString(),
                new RoomInput("권한 확인 방", OffsetDateTime.parse("2027-01-01T00:00:00Z"),
                        "Asia/Seoul", "방장별명", true, true)).body().id());
    }

    private JsonNode createTask(long userId) throws Exception {
        var body = Map.of("title", "권한 확인 업무", "dueAt", "2027-01-01T00:00:00Z", "requiredSkills", java.util.List.of(),
                "estimatedMinutes", 30, "stepTexts", java.util.List.of("자료 정리"));
        return json.readTree(send(post(taskPath()).header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)), userId)
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
    }

    private String taskPath() { return "/api/v1/rooms/" + roomId + "/tasks"; }

    private ResultActions send(MockHttpServletRequestBuilder request, long userId) throws Exception {
        return mvc.perform(request.header("Authorization", "Bearer " + tokens.issue(userId).accessToken()));
    }

    private void authenticate(long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(decoder.decode(tokens.issue(userId).accessToken()), java.util.List.of()));
    }

    private void error(ResultActions result, int statusCode, String code) throws Exception {
        var response = result.andExpect(status().is(statusCode)).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.message").isNotEmpty()).andExpect(jsonPath("$.fieldErrors").isArray())
                .andReturn().getResponse();
        JsonNode body = json.readTree(response.getContentAsString());
        assertThat(body.size()).isEqualTo(4);
        assertThat(body.get("requestId").asString()).isNotBlank().isEqualTo(response.getHeader("X-Request-Id"));
    }
}
