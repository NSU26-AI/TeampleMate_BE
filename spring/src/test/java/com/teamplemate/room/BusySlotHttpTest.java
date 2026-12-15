package com.teamplemate.room;

import static org.assertj.core.api.Assertions.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestConfig.class)
class BusySlotHttpTest {
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService rooms;
    @Autowired JsonMapper json;

    @Test
    void returnsOnlyActiveMembersConfirmedBusyIntervalsWithNoPrivateFields() throws Exception {
        long owner = user(); long member = user(); long outsider = user(); long left = user();
        long room = Long.parseLong(rooms.create(owner, UUID.randomUUID().toString(),
                new RoomInput("바쁨 조회 방", OffsetDateTime.parse("2027-01-01T00:00:00Z"),
                        "Asia/Seoul", "방장별명", true, true)).body().id());
        long memberId = membership(room, member, "활성팀원", "ACTIVE");
        membership(room, left, "퇴장팀원", "LEFT");
        long confirmed = timetable(member, "CONFIRMED", 1);
        long draft = timetable(member, "DRAFT", 2);
        long leftConfirmed = timetable(left, "CONFIRMED", 1);
        long archived = timetable(member, "ARCHIVED", 3);
        weekly(member, confirmed, "비공개 과목", "비공개 강의실", 1, "09:00", "10:00");
        weekly(member, draft, "초안 과목", "초안 위치", 1, "10:00", "11:00");
        weekly(member, archived, "이전 과목", "이전 위치", 1, "09:00", "10:00");
        jdbc.update("""
                INSERT INTO schedule_events(user_id, kind, title, recurrence, starts_at, ends_at,
                  timezone, created_at, updated_at)
                VALUES (?, 'WORK', '비공개 일정', 'ONCE', '2026-12-14T00:45:00Z',
                  '2026-12-14T01:15:00Z', 'Asia/Seoul', now(), now())
                """, member);
        weekly(left, leftConfirmed, "퇴장 과목", "퇴장 위치", 1, "09:00", "10:00");
        String path = "/api/v1/rooms/" + room + "/busy-slots?from=2026-12-14T00%3A30%3A00Z&to=2026-12-14T02%3A00%3A00Z";
        try (var http = HttpClient.newHttpClient()) {
            var denied = get(http, path, outsider);
            assertThat(denied.statusCode()).isEqualTo(403);
            var result = get(http, path, owner);
            assertThat(result.statusCode()).isEqualTo(200);
            assertThat(result.headers().firstValue("Cache-Control")).contains("no-store");
            var slots = json.readTree(result.body());
            assertThat(slots.size()).isEqualTo(2);
            assertThat(slots.get(0).size()).isEqualTo(3);
            assertThat(slots.get(0).get("memberId").asString()).isEqualTo(Long.toString(memberId));
            assertThat(slots.get(0).get("startsAt").asString()).isEqualTo("2026-12-14T00:30:00Z");
            assertThat(slots.get(0).get("endsAt").asString()).isEqualTo("2026-12-14T01:00:00Z");
            assertThat(slots.get(1).get("memberId").asString()).isEqualTo(Long.toString(memberId));
            assertThat(slots.get(1).get("startsAt").asString()).isEqualTo("2026-12-14T00:45:00Z");
            assertThat(slots.get(1).get("endsAt").asString()).isEqualTo("2026-12-14T01:15:00Z");
            assertThat(result.body()).doesNotContain("비공개", "과목", "강의실", "kind", "title", "location", "timetableId", "WORK");
            assertThat(get(http, "/api/v1/rooms/" + room + "/busy-slots?from=bad&to=bad", owner).statusCode()).isEqualTo(400);
            assertThat(get(http, "/api/v1/rooms/" + room + "/busy-slots?from=2026-12-14T02%3A00%3A00Z&to=2026-12-14T00%3A00%3A00Z", owner).statusCode()).isEqualTo(400);
        }
    }

    @Test
    void weeklyValidityAndBadQueryBoundaries() throws Exception {
        long owner = user();
        long room = Long.parseLong(rooms.create(owner, UUID.randomUUID().toString(),
                new RoomInput("유효 기간 방", OffsetDateTime.parse("2027-01-01T00:00:00Z"),
                        "Asia/Seoul", "방장별명", true, true)).body().id());
        long confirmed = timetable(owner, "CONFIRMED", 1);
        weekly(owner, confirmed, "한 주 수업", "비공개", 1, "09:00", "10:00");
        jdbc.update("UPDATE schedule_events SET valid_from = DATE '2026-12-14', "
                + "valid_until = DATE '2026-12-14' WHERE timetable_id = ?", confirmed);
        try (var http = HttpClient.newHttpClient()) {
            String base = "/api/v1/rooms/" + room + "/busy-slots";
            var first = get(http, base + "?from=2026-12-14T00%3A00%3A00Z&to=2026-12-21T00%3A00%3A00Z", owner);
            assertThat(first.statusCode()).isEqualTo(200);
            assertThat(json.readTree(first.body()).size()).isEqualTo(1);
            var later = get(http, base + "?from=2026-12-21T00%3A00%3A00Z&to=2026-12-28T00%3A00%3A00Z", owner);
            assertThat(later.statusCode()).isEqualTo(200);
            assertThat(json.readTree(later.body()).size()).isZero();
            assertThat(get(http, base + "?from=2026-12-14T00%3A00%3A00Z", owner).statusCode()).isEqualTo(400);
            assertThat(get(http, base + "?from=2026-12-14T00%3A00%3A00Z&to=2028-01-01T00%3A00%3A00Z", owner).statusCode()).isEqualTo(400);
        }
    }

    private long user() { return users.signIn("busy-" + UUID.randomUUID(), "시험사용자"); }
    private long membership(long room, long user, String nickname, String status) {
        return jdbc.queryForObject("""
                INSERT INTO room_members(room_id,user_id,nickname,role,status,schedule_consent_at,
                  contribution_notice_at,joined_at,created_at,updated_at)
                VALUES (?, ?, ?, 'MEMBER', ?, now(), now(), now(), now(), now()) RETURNING id
                """, Long.class, room, user, nickname, status);
    }
    private long timetable(long user, String state, int version) {
        return jdbc.queryForObject("""
                INSERT INTO timetables(user_id,version,state,created_at,updated_at)
                VALUES (?, ?, ?, now(), now()) RETURNING id
                """, Long.class, user, version, state);
    }
    private void weekly(long user, long timetable, String title, String location, int day,
            String start, String end) {
        jdbc.update("""
                INSERT INTO schedule_events(user_id,timetable_id,kind,title,location,recurrence,
                  day_of_week,start_time,end_time,timezone,created_at,updated_at)
                VALUES (?, ?, 'CLASS', ?, ?, 'WEEKLY', ?, CAST(? AS time), CAST(? AS time),
                  'Asia/Seoul', now(), now())
                """, user, timetable, title, location, day, start, end);
    }
    private HttpResponse<String> get(HttpClient http, String path, long user) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + tokens.issue(user).accessToken()).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
