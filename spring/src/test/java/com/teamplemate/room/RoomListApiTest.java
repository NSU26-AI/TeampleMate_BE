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
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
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
class RoomListApiTest {
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService creation;
    @Autowired TaskCreationService tasks;
    private long userId;

    @BeforeEach
    void setup() { userId = user(); }

    @Test
    void noRoomsIsEmptyPageWithoutCursor() throws Exception {
        JsonNode page = page(null, null);
        assertThat(page.size()).isEqualTo(2);
        assertThat(page.get("items").isEmpty()).isTrue();
        assertThat(page.get("nextCursor").isNull()).isTrue();
    }

    @Test
    void includesOwnerAndActiveMemberButNotLeftOrUnrelatedRooms() throws Exception {
        long own = room(userId, "내 방");
        long otherUser = user();
        long joined = room(otherUser, "참여 방");
        long left = room(otherUser, "퇴장 방");
        room(otherUser, "남의 방");
        join(joined, userId, "ACTIVE");
        join(left, userId, "LEFT");
        assertThat(ids(page(null, null))).containsExactly(Long.toString(joined), Long.toString(own));
    }

    @Test
    void returnsActualRoomFieldsAndKeepsClosedRoomIfMembershipIsActive() throws Exception {
        long room = room(userId, "설정 확인");
        jdbc.update("""
                UPDATE rooms SET timezone = 'UTC', phase = 'CLOSED', complaint_batch_time = '18:15',
                    is_demo = true, version = 5 WHERE id = ?
                """, room);
        JsonNode item = page(null, null).get("items").get(0);
        assertThat(item.size()).isEqualTo(11);
        assertThat(item.get("id").asString()).isEqualTo(Long.toString(room));
        assertThat(item.get("name").asString()).isEqualTo("설정 확인");
        assertThat(item.get("deadlineAt").asString()).isEqualTo("2027-01-01T00:00:00Z");
        assertThat(item.get("timezone").asString()).isEqualTo("UTC");
        assertThat(item.get("phase").asString()).isEqualTo("CLOSED");
        assertThat(item.get("version").asInt()).isEqualTo(5);
        assertThat(item.get("complaintBatchTime").asString()).isEqualTo("18:15");
        assertThat(item.get("isDemo").asBoolean()).isTrue();
        assertThat(item.get("progressPercent").asInt()).isZero();
        assertThat(item.get("nextMeetingId").isNull()).isTrue();
        assertThat(item.get("nextMilestoneId").isNull()).isTrue();
        assertThat(item.has("ownerMemberId")).isFalse();
        assertThat(item.has("userId")).isFalse();
    }

    @Test
    void complaintBatchTimeIsStoredAndReadWithoutTimezoneShift() throws Exception {
        long room = room(userId, "배치 시각");
        assertThat(jdbc.queryForObject("SELECT complaint_batch_time::text FROM rooms WHERE id = ?", String.class, room))
                .isEqualTo("21:00:00");
        assertThat(page(null, null).get("items").get(0).get("complaintBatchTime").asString()).isEqualTo("21:00");
    }

    @Test
    void defaultPageSizeIsTwentyAndMaximumIsAccepted() throws Exception {
        for (int i = 0; i < 21; i++) room(userId, "방 " + i);
        JsonNode first = page(null, null);
        assertThat(first.get("items").size()).isEqualTo(20);
        assertThat(first.get("nextCursor").isString()).isTrue();
        JsonNode second = page(first.get("nextCursor").asString(), null);
        assertThat(second.get("items").size()).isEqualTo(1);
        assertThat(second.get("nextCursor").isNull()).isTrue();
        JsonNode max = page(null, "100");
        assertThat(max.get("items").size()).isEqualTo(21);
        assertThat(max.get("nextCursor").isNull()).isTrue();
    }

    @Test
    void equalCreatedTimesUseDescendingIdWithNoDuplicatesAcrossPages() throws Exception {
        var expected = new ArrayList<String>();
        for (int i = 0; i < 5; i++) expected.add(Long.toString(room(userId, "동일 시각 " + i)));
        java.util.Collections.reverse(expected);
        jdbc.update("UPDATE rooms SET created_at = ? WHERE id IN (SELECT room_id FROM room_members WHERE user_id = ?)",
                Timestamp.from(Instant.parse("2026-12-14T01:02:03.123456Z")), userId);
        var found = new ArrayList<String>();
        String cursor = null;
        do {
            JsonNode page = page(cursor, "2");
            found.addAll(ids(page));
            cursor = page.get("nextCursor").isNull() ? null : page.get("nextCursor").asString();
        } while (cursor != null);
        assertThat(found).containsExactlyElementsOf(expected);
        assertThat(found).doesNotHaveDuplicates();
    }

    @Test
    void createdAtSortWinsOverIdAndNewRoomDoesNotShiftNextPage() throws Exception {
        long oldId = room(userId, "작은 ID 최근 방");
        long newId = room(userId, "큰 ID 예전 방");
        jdbc.update("UPDATE rooms SET created_at = ? WHERE id = ?", Timestamp.from(Instant.parse("2026-12-01T00:00:00Z")), newId);
        JsonNode first = page(null, "1");
        assertThat(ids(first)).containsExactly(Long.toString(oldId));
        room(userId, "조회 중 생성 방");
        assertThat(ids(page(first.get("nextCursor").asString(), "1"))).containsExactly(Long.toString(newId));
    }

    @Test
    void leftMembershipIsRecheckedDuringPaginationAndAcrossRepeatedRequests() throws Exception {
        long owner = user();
        long first = room(owner, "첫 번째 방");
        long second = room(owner, "두 번째 방");
        join(first, userId, "ACTIVE");
        join(second, userId, "ACTIVE");
        JsonNode before = page(null, "1");
        jdbc.update("UPDATE room_members SET status = 'LEFT' WHERE room_id = ? AND user_id = ?", first, userId);
        JsonNode after = page(before.get("nextCursor").asString(), "1");
        assertThat(ids(after)).isEmpty();
        assertThat(after.get("nextCursor").isNull()).isTrue();
        assertThat(ids(page(null, "100"))).containsExactly(Long.toString(second));
    }

    @Test
    void progressUsesAllChecklistStepsAndExcludesCancelledAndInactiveTasks() throws Exception {
        long room = room(userId, "집계 방");
        long first = task(room, 2);
        long second = task(room, 8);
        complete(first, 1);
        complete(second, 1);
        long cancelled = task(room, 1);
        complete(cancelled, 1);
        jdbc.update("UPDATE tasks SET status = 'CANCELLED' WHERE id = ?", cancelled);
        long draft = task(room, 1);
        complete(draft, 1);
        jdbc.update("UPDATE tasks SET is_active = false WHERE id = ?", draft);
        assertThat(page(null, null).get("items").get(0).get("progressPercent").asInt()).isEqualTo(20);
    }

    @Test
    void progressRoundsDownAndCompletedTasksRemainInTotal() throws Exception {
        long room = room(userId, "진행 방");
        long task = task(room, 3);
        complete(task, 1);
        assertThat(page(null, null).get("items").get(0).get("progressPercent").asInt()).isEqualTo(33);
        complete(task, 3);
        jdbc.update("UPDATE tasks SET status = 'DONE' WHERE id = ?", task);
        assertThat(page(null, null).get("items").get(0).get("progressPercent").asInt()).isEqualTo(100);
    }

    @Test
    void roomProgressDoesNotMixOtherRoomTasks() throws Exception {
        long mine = room(userId, "내 방");
        long theirs = room(user(), "다른 사람 방");
        task(mine, 2);
        long done = task(theirs, 1);
        complete(done, 1);
        assertThat(page(null, null).get("items").get(0).get("progressPercent").asInt()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "0", "-1", "101", "abc", "1.5", "2147483648"})
    void invalidLimitIsCommon400(String limit) throws Exception {
        error(request(userId, null, limit), 400, "VALIDATION_ERROR");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "!bad!", "a", "AAAA", "a|b", "YWJj"})
    void invalidCursorIsCommon400(String cursor) throws Exception {
        error(request(userId, cursor, null), 400, "VALIDATION_ERROR");
    }

    @Test
    void malformedCursorPayloadAndOtherUsersCursorAreRejected() throws Exception {
        for (String raw : List.of("1|" + userId + "|+999999999-12-31T23:59:59Z|1",
                "1|" + userId + "|2026-12-14T00:00:00Z|9223372036854775808",
                "1|" + userId + "|2026-12-14T00:00:00Z|0",
                "2|" + userId + "|2026-12-14T00:00:00Z|1")) {
            error(request(userId, Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8)), null),
                    400, "VALIDATION_ERROR");
        }
        room(userId, "커서 방1");
        room(userId, "커서 방2");
        String cursor = page(null, "1").get("nextCursor").asString();
        error(request(user(), cursor, "1"), 400, "VALIDATION_ERROR");
    }

    @Test
    void authenticationAndActiveUserAreRequired() throws Exception {
        error(mvc.perform(get("/api/v1/rooms")), 401, "UNAUTHENTICATED");
        error(mvc.perform(get("/api/v1/rooms").header("Authorization", "Bearer invalid")), 401, "UNAUTHENTICATED");
        error(request(Long.MAX_VALUE, null, null), 401, "UNAUTHENTICATED");
        room(userId, "탈퇴 전 방");
        jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", userId);
        error(request(userId, null, null), 401, "UNAUTHENTICATED");
    }

    @Test
    void arbitraryUserHeaderAndQueryCannotChooseAnotherUsersRooms() throws Exception {
        long other = user();
        room(other, "비공개 방");
        var response = mvc.perform(get("/api/v1/rooms").header("Authorization", "Bearer " + tokens.issue(userId).accessToken())
                        .header("X-User-Id", other).param("userId", Long.toString(other)))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse();
        assertThat(json.readTree(response.getContentAsString()).get("items").isEmpty()).isTrue();
    }

    private long user() { return users.signIn("room-list-" + UUID.randomUUID(), "테스트"); }

    private long room(long owner, String name) {
        return Long.parseLong(creation.create(owner, UUID.randomUUID().toString(),
                new RoomInput(name, OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장별명", true, true))
                .body().id());
    }

    private void join(long room, long user, String status) {
        jdbc.update("""
                INSERT INTO room_members(room_id, user_id, nickname, role, status, schedule_consent_at,
                    contribution_notice_at, joined_at, created_at, updated_at)
                VALUES (?, ?, '참여자', 'MEMBER', ?, now(), now(), now(), now(), now())
                """, room, user, status);
    }

    private long task(long room, int steps) {
        long owner = jdbc.queryForObject("SELECT owner_member_id FROM rooms WHERE id = ?", Long.class, room);
        return tasks.createManual(room, owner, new TaskCreationService.NewTaskCommand("집계 업무", null,
                Instant.parse("2027-01-01T00:00:00Z"), null, List.of(), 30,
                java.util.stream.IntStream.range(0, steps).mapToObj(i -> "단계 " + i).toList(), List.of(), null));
    }

    private void complete(long task, int steps) {
        jdbc.update("""
                UPDATE task_steps SET completed_at = now(), completed_by_member_id = 1
                WHERE task_id = ? AND position < ?
                """, task, steps);
    }

    private JsonNode page(String cursor, String limit) throws Exception {
        return json.readTree(request(userId, cursor, limit).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    private ResultActions request(long user, String cursor, String limit) throws Exception {
        var request = get("/api/v1/rooms").header("Authorization", "Bearer " + tokens.issue(user).accessToken());
        if (cursor != null) request.param("cursor", cursor);
        if (limit != null) request.param("limit", limit);
        return mvc.perform(request);
    }

    private List<String> ids(JsonNode page) {
        var ids = new ArrayList<String>();
        for (JsonNode room : page.get("items")) ids.add(room.get("id").asString());
        return ids;
    }

    private void error(ResultActions result, int statusCode, String code) throws Exception {
        var response = result.andExpect(status().is(statusCode)).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.fieldErrors").isArray()).andReturn().getResponse();
        JsonNode error = json.readTree(response.getContentAsString());
        assertThat(error.size()).isEqualTo(4);
        assertThat(error.get("requestId").asString()).isNotBlank().isEqualTo(response.getHeader("X-Request-Id"));
    }
}
