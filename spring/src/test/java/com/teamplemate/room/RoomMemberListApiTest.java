package com.teamplemate.room;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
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
class RoomMemberListApiTest {
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService creation;
    private long roomId;
    private long ownerUser;
    private long ownerMember;
    private long memberUser;
    private long memberId;

    @BeforeEach
    void setup() {
        ownerUser = user();
        roomId = room(ownerUser);
        ownerMember = ownerMember(roomId);
        if (ownerMember == ownerUser) {
            roomId = room(ownerUser);
            ownerMember = ownerMember(roomId);
        }
        memberUser = user();
        memberId = join(roomId, memberUser, "팀원별명", "ACTIVE");
    }

    @Test
    void ownerReceivesMemberArrayWithOnlyPublicContractFields() throws Exception {
        var response = request(Long.toString(roomId), ownerUser).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse();
        JsonNode result = json.readTree(response.getContentAsString());
        assertThat(result.isArray()).isTrue();
        assertThat(result.size()).isEqualTo(2);
        JsonNode owner = find(result, ownerMember);
        assertThat(ownerMember).isNotEqualTo(ownerUser);
        assertThat(owner.get("id").asString()).isEqualTo(Long.toString(ownerMember));
        assertThat(owner.get("nickname").asString()).isEqualTo("방장별명");
        assertThat(owner.get("role").asString()).isEqualTo("OWNER");
        assertThat(owner.get("status").asString()).isEqualTo("ACTIVE");
        assertThat(owner.get("isMe").asBoolean()).isTrue();
        for (JsonNode member : result) {
            assertThat(member.size()).isEqualTo(6);
            assertThat(member.get("id").isString()).isTrue();
            assertThat(member.get("skills").isArray()).isTrue();
            assertThat(member.has("userId")).isFalse();
            assertThat(member.has("roomId")).isFalse();
            assertThat(member.has("scheduleConsentAt")).isFalse();
            assertThat(member.has("kakaoSubject")).isFalse();
            assertThat(member.has("notificationEnabled")).isFalse();
        }
        assertThat(find(result, memberId).get("isMe").asBoolean()).isFalse();
    }

    @Test
    void ordinaryMemberCanReadSameRosterAsOwner() throws Exception {
        JsonNode roster = roster(memberUser);
        assertThat(roster).isEqualTo(roster(ownerUser));
        JsonNode member = find(roster, memberId);
        assertThat(member.get("nickname").asString()).isEqualTo("팀원별명");
        assertThat(member.get("role").asString()).isEqualTo("MEMBER");
        assertThat(member.get("isMe").asBoolean()).isTrue();
        assertThat(find(roster, ownerMember).get("isMe").asBoolean()).isFalse();
    }

    @Test
    void skillsAreSortedAndUsersWithoutSkillsRemainInRoster() throws Exception {
        skill(ownerUser, "SPRING");
        skill(ownerUser, "FIGMA");
        JsonNode result = roster(ownerUser);
        assertThat(strings(find(result, ownerMember).get("skills"))).containsExactly("FIGMA", "SPRING");
        assertThat(strings(find(result, memberId).get("skills"))).isEmpty();
    }

    @Test
    void leftAndWithdrawnSubjectsAreExcludedWithoutDeletingMembershipHistory() throws Exception {
        long leftUser = user();
        long leftId = join(roomId, leftUser, "퇴장멤버", "LEFT");
        long withdrawnUser = user();
        long withdrawnId = join(roomId, withdrawnUser, "탈퇴멤버", "ACTIVE");
        skill(withdrawnUser, "FIGMA");
        jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", withdrawnUser);
        JsonNode roster = roster(ownerUser);
        assertThat(ids(roster)).containsExactly(Long.toString(memberId), Long.toString(ownerMember));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_members WHERE id IN (?, ?)", Integer.class,
                leftId, withdrawnId)).isEqualTo(2);
    }

    @Test
    void withdrawnOwnerIsExcludedWhenAnActiveOrdinaryMemberReads() throws Exception {
        jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", ownerUser);
        assertThat(ids(roster(memberUser))).containsExactly(Long.toString(memberId));
    }

    @Test
    void anotherRoomsMembersAndSkillsNeverAppear() throws Exception {
        long otherUser = user();
        long otherRoom = room(otherUser);
        long outsider = join(otherRoom, user(), "다른방멤버", "ACTIVE");
        skill(otherUser, "OTHER_ROOM_SKILL");
        assertThat(ids(roster(ownerUser))).containsExactly(Long.toString(memberId), Long.toString(ownerMember));
        assertThat(ids(roster(ownerUser))).doesNotContain(Long.toString(outsider), Long.toString(ownerMember(otherRoom)));
    }

    @Test
    void roomNicknameDoesNotChangeWithGlobalProfileNickname() throws Exception {
        jdbc.update("UPDATE users SET nickname = '전역변경' WHERE id = ?", memberUser);
        assertThat(find(roster(ownerUser), memberId).get("nickname").asString()).isEqualTo("팀원별명");
    }

    @Test
    void memberOrderingUsesCreatedAtThenIdDescending() throws Exception {
        Timestamp time = Timestamp.from(Instant.parse("2026-12-14T01:02:03Z"));
        jdbc.update("UPDATE room_members SET created_at = ? WHERE room_id = ?", time, roomId);
        assertThat(ids(roster(ownerUser))).containsExactly(Long.toString(memberId), Long.toString(ownerMember));
        jdbc.update("UPDATE room_members SET created_at = ? WHERE id = ?",
                Timestamp.from(Instant.parse("2026-12-13T01:02:03Z")), memberId);
        assertThat(ids(roster(ownerUser))).containsExactly(Long.toString(ownerMember), Long.toString(memberId));
    }

    @Test
    void skillChangesAndMemberDepartureAreReflectedOnNextRequest() throws Exception {
        assertThat(strings(find(roster(ownerUser), memberId).get("skills"))).isEmpty();
        skill(memberUser, "JAVA");
        assertThat(strings(find(roster(ownerUser), memberId).get("skills"))).containsExactly("JAVA");
        jdbc.update("UPDATE room_members SET status = 'LEFT' WHERE id = ?", memberId);
        assertThat(ids(roster(ownerUser))).containsExactly(Long.toString(ownerMember));
    }

    @ParameterizedTest
    @ValueSource(strings = {"outsider", "left", "withdrawn", "missing", "other-room-owner"})
    void requesterMustBeActiveUserAndActiveMember(String scenario) throws Exception {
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
    void missingRoomIsForbiddenAndIdentityHeadersCannotGrantAccess() throws Exception {
        error(request(Long.toString(Long.MAX_VALUE), ownerUser), 403, "FORBIDDEN");
        String path = "/api/v1/rooms/" + roomId + "/members";
        error(mvc.perform(get(path).header("X-User-Id", ownerUser)), 401, "UNAUTHENTICATED");
        error(mvc.perform(get(path).header("Authorization", "Bearer invalid")), 401, "UNAUTHENTICATED");
        error(mvc.perform(get(path).header("Authorization", "Bearer " + tokens.issue(user()).accessToken())
                .header("X-User-Id", ownerUser).param("userId", Long.toString(ownerUser))), 403, "FORBIDDEN");
    }

    @Test
    void sameJwtStopsWorkingAfterRequesterLeaves() throws Exception {
        String token = tokens.issue(memberUser).accessToken();
        String path = "/api/v1/rooms/" + roomId + "/members";
        mvc.perform(get(path).header("Authorization", "Bearer " + token)).andExpect(status().isOk());
        jdbc.update("UPDATE room_members SET status = 'LEFT' WHERE id = ?", memberId);
        error(mvc.perform(get(path).header("Authorization", "Bearer " + token)), 403, "FORBIDDEN");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "01", "+1", "abc", "1.5", " ", "9223372036854775808"})
    void invalidRoomIdUsesCommon400(String id) throws Exception {
        error(request(id, ownerUser), 400, "VALIDATION_ERROR");
    }

    private long user() { return users.signIn("room-members-" + UUID.randomUUID(), "전역이름"); }

    private long room(long owner) {
        return Long.parseLong(creation.create(owner, UUID.randomUUID().toString(),
                new RoomInput("팀원 조회 방", OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장별명", true, true))
                .body().id());
    }

    private long ownerMember(long room) {
        return jdbc.queryForObject("SELECT owner_member_id FROM rooms WHERE id = ?", Long.class, room);
    }

    private long join(long room, long user, String nickname, String status) {
        return jdbc.queryForObject("""
                INSERT INTO room_members(room_id, user_id, nickname, role, status, schedule_consent_at,
                    contribution_notice_at, joined_at, created_at, updated_at)
                VALUES (?, ?, ?, 'MEMBER', ?, now(), now(), now(), now(), now()) RETURNING id
                """, Long.class, room, user, nickname, status);
    }

    private void skill(long user, String key) {
        jdbc.update("INSERT INTO user_skills(user_id, skill_key, created_at, updated_at) VALUES (?, ?, now(), now())", user, key);
    }

    private ResultActions request(String room, long user) throws Exception {
        return mvc.perform(get("/api/v1/rooms/{roomId}/members", room)
                .header("Authorization", "Bearer " + tokens.issue(user).accessToken()));
    }

    private JsonNode roster(long user) throws Exception {
        return json.readTree(request(Long.toString(roomId), user).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    private JsonNode find(JsonNode roster, long id) {
        for (JsonNode member : roster) if (member.get("id").asString().equals(Long.toString(id))) return member;
        throw new AssertionError("조회 결과에 멤버가 없습니다.");
    }

    private List<String> ids(JsonNode roster) {
        var result = new ArrayList<String>();
        for (JsonNode member : roster) result.add(member.get("id").asString());
        return result;
    }

    private List<String> strings(JsonNode array) {
        var result = new ArrayList<String>();
        for (JsonNode value : array) result.add(value.asString());
        return result;
    }

    private void error(ResultActions result, int statusCode, String code) throws Exception {
        var response = result.andExpect(status().is(statusCode)).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.fieldErrors").isArray()).andReturn().getResponse();
        JsonNode body = json.readTree(response.getContentAsString());
        assertThat(body.size()).isEqualTo(4);
        assertThat(body.get("requestId").asString()).isNotBlank().isEqualTo(response.getHeader("X-Request-Id"));
    }
}
