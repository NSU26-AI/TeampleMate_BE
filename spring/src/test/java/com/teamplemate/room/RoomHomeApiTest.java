package com.teamplemate.room;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.task.service.TaskCreationService;
import com.teamplemate.user.service.UserService;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestConfig.class)
class RoomHomeApiTest {
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService creation;
    @Autowired TaskCreationService tasks;
    private long roomId;
    private long ownerUser;
    private long memberUser;
    private long memberId;

    @BeforeEach
    void setup() {
        ownerUser = user();
        roomId = room(ownerUser);
        memberUser = user();
        memberId = jdbc.queryForObject("""
                INSERT INTO room_members(room_id, user_id, nickname, role, status, schedule_consent_at,
                    contribution_notice_at, joined_at, created_at, updated_at)
                VALUES (?, ?, '일반멤버', 'MEMBER', 'ACTIVE', now(), now(), now(), now(), now()) RETURNING id
                """, Long.class, roomId, memberUser);
    }

    @Test
    void activeOwnerReceivesFullRoomContractWithoutInternalFields() throws Exception {
        var response = request(Long.toString(roomId), ownerUser).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse();
        JsonNode home = json.readTree(response.getContentAsString());
        assertThat(home.size()).isEqualTo(11);
        assertThat(home.get("id").asString()).isEqualTo(Long.toString(roomId));
        assertThat(home.get("name").asString()).isEqualTo("방 홈 확인");
        assertThat(home.get("deadlineAt").asString()).isEqualTo("2027-01-01T00:00:00Z");
        assertThat(home.get("timezone").asString()).isEqualTo("Asia/Seoul");
        assertThat(home.get("phase").asString()).isEqualTo("PLANNING");
        assertThat(home.get("version").asInt()).isEqualTo(1);
        assertThat(home.get("progressPercent").asInt()).isZero();
        assertThat(home.get("complaintBatchTime").asString()).isEqualTo("21:00");
        assertThat(home.get("isDemo").asBoolean()).isFalse();
        assertThat(home.get("nextMeetingId").isNull()).isTrue();
        assertThat(home.get("nextMilestoneId").isNull()).isTrue();
        assertThat(home.has("ownerMemberId")).isFalse();
        assertThat(home.has("userId")).isFalse();
        assertThat(home.has("demoClockAt")).isFalse();
    }

    @Test
    void ordinaryActiveMemberCanReadSameRoom() throws Exception {
        assertThat(home(memberUser)).isEqualTo(home(ownerUser));
    }

    @Test
    void actualSettingsAreReturnedAndClosedRoomStillAllowsActiveMembers() throws Exception {
        jdbc.update("""
                UPDATE rooms SET name = '변경된 방', timezone = 'America/New_York', phase = 'CLOSED',
                    complaint_batch_time = '18:45', is_demo = true, version = 7 WHERE id = ?
                """, roomId);
        JsonNode home = home(memberUser);
        assertThat(home.get("name").asString()).isEqualTo("변경된 방");
        assertThat(home.get("timezone").asString()).isEqualTo("America/New_York");
        assertThat(home.get("phase").asString()).isEqualTo("CLOSED");
        assertThat(home.get("complaintBatchTime").asString()).isEqualTo("18:45");
        assertThat(home.get("version").asInt()).isEqualTo(7);
        assertThat(home.get("isDemo").asBoolean()).isTrue();
    }

    @Test
    void homeMatchesSameRoomInMyRoomListIncludingWeightedStepProgress() throws Exception {
        long first = task(roomId, 2);
        task(roomId, 3);
        complete(first, 1);
        long cancelled = task(roomId, 1);
        complete(cancelled, 1);
        jdbc.update("UPDATE tasks SET status = 'CANCELLED' WHERE id = ?", cancelled);
        long draft = task(roomId, 1);
        complete(draft, 1);
        jdbc.update("UPDATE tasks SET is_active = false WHERE id = ?", draft);
        JsonNode home = home(ownerUser);
        assertThat(home.get("progressPercent").asInt()).isEqualTo(20);
        JsonNode list = json.readTree(mvc.perform(get("/api/v1/rooms")
                        .header("Authorization", "Bearer " + tokens.issue(ownerUser).accessToken()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(home).isEqualTo(list.get("items").get(0));
    }

    @Test
    void progressIsFreshOnRepeatedRequestsAndDoesNotMixAnotherRoomsTasks() throws Exception {
        long ownTask = task(roomId, 2);
        long otherRoom = room(user());
        long otherTask = task(otherRoom, 1);
        complete(otherTask, 1);
        assertThat(home(ownerUser).get("progressPercent").asInt()).isZero();
        complete(ownTask, 1);
        assertThat(home(ownerUser).get("progressPercent").asInt()).isEqualTo(50);
    }

    @ParameterizedTest
    @ValueSource(strings = {"outsider", "left", "withdrawn", "missing", "other-room-owner"})
    void membershipAndUserFailuresUseCommonErrorContract(String scenario) throws Exception {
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
            case "other-room-owner" -> {
                user = user();
                room(user);
            }
            default -> throw new AssertionError(scenario);
        }
        error(request(Long.toString(roomId), user), status, code);
    }

    @Test
    void missingRoomUsesExistingForbiddenMembershipContract() throws Exception {
        error(request(Long.toString(Long.MAX_VALUE), ownerUser), 403, "FORBIDDEN");
    }

    @Test
    void anonymousInvalidTokenAndSpoofedIdentityCannotReadHome() throws Exception {
        String path = "/api/v1/rooms/" + roomId;
        error(mvc.perform(get(path).header("X-User-Id", ownerUser)), 401, "UNAUTHENTICATED");
        error(mvc.perform(get(path).header("Authorization", "Bearer invalid")), 401, "UNAUTHENTICATED");
        error(mvc.perform(get(path).header("Authorization", "Bearer " + tokens.issue(user()).accessToken())
                .header("X-User-Id", ownerUser).param("userId", Long.toString(ownerUser))), 403, "FORBIDDEN");
    }

    @Test
    void sameJwtIsRejectedAfterMemberLeaves() throws Exception {
        String token = tokens.issue(memberUser).accessToken();
        mvc.perform(get("/api/v1/rooms/" + roomId).header("Authorization", "Bearer " + token)).andExpect(status().isOk());
        jdbc.update("UPDATE room_members SET status = 'LEFT' WHERE id = ?", memberId);
        error(mvc.perform(get("/api/v1/rooms/" + roomId).header("Authorization", "Bearer " + token)), 403, "FORBIDDEN");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "01", "+1", "abc", "1.5", " ", "9223372036854775808"})
    void invalidRoomIdIsCommon400(String id) throws Exception {
        error(request(id, ownerUser), 400, "VALIDATION_ERROR");
    }

    private long user() { return users.signIn("room-home-" + UUID.randomUUID(), "테스트"); }

    private long room(long owner) {
        return Long.parseLong(creation.create(owner, UUID.randomUUID().toString(),
                new RoomInput("방 홈 확인", OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장별명", true, true))
                .body().id());
    }

    private long task(long room, int steps) {
        long owner = jdbc.queryForObject("SELECT owner_member_id FROM rooms WHERE id = ?", Long.class, room);
        return tasks.createManual(room, owner, new TaskCreationService.NewTaskCommand("홈 진행 업무", null,
                Instant.parse("2027-01-01T00:00:00Z"), null, List.of(), 30,
                java.util.stream.IntStream.range(0, steps).mapToObj(i -> "단계 " + i).toList(), List.of(), null));
    }

    private void complete(long task, int steps) {
        jdbc.update("""
                UPDATE task_steps SET completed_at = now(), completed_by_member_id = 1
                WHERE task_id = ? AND position < ?
                """, task, steps);
    }

    private ResultActions request(String id, long user) throws Exception {
        return mvc.perform(get("/api/v1/rooms/{roomId}", id)
                .header("Authorization", "Bearer " + tokens.issue(user).accessToken()));
    }

    private JsonNode home(long user) throws Exception {
        return json.readTree(request(Long.toString(roomId), user).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    private void error(ResultActions result, int statusCode, String code) throws Exception {
        var response = result.andExpect(status().is(statusCode)).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.fieldErrors").isArray()).andReturn().getResponse();
        JsonNode body = json.readTree(response.getContentAsString());
        assertThat(body.size()).isEqualTo(4);
        assertThat(body.get("requestId").asString()).isNotBlank().isEqualTo(response.getHeader("X-Request-Id"));
    }
}
