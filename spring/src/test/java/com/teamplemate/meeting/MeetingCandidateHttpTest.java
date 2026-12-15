package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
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
class MeetingCandidateHttpTest {
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired RoomCreationService rooms;
    @Autowired AccessTokens tokens;
    @Autowired JsonMapper json;

    @Test
    void calculatesAndReplaysCandidatesUsingConfirmedAndPersonalSchedules() throws Exception {
        long owner = users.signIn("candidate-" + UUID.randomUUID(), "방장");
        long mate = users.signIn("candidate-" + UUID.randomUUID(), "팀원");
        long outsider = users.signIn("candidate-" + UUID.randomUUID(), "외부인");
        long room = room(owner);
        long otherRoom = room(outsider);
        long ownerMember = jdbc.queryForObject("select id from room_members where room_id=? and user_id=?",
                Long.class, room, owner);
        long mateMember = jdbc.queryForObject("""
                insert into room_members(room_id,user_id,nickname,role,status,schedule_consent_at,
                  contribution_notice_at,joined_at,created_at,updated_at)
                values (?,?,'팀원별명','MEMBER','ACTIVE',now(),now(),now(),now(),now()) returning id
                """, Long.class, room, mate);
        // 초안 수업은 제외하고 개인 일정은 반영한다.
        long draft = jdbc.queryForObject("""
                insert into timetables(user_id,version,state,created_at,updated_at)
                values (?,1,'DRAFT',now(),now()) returning id
                """, Long.class, owner);
        jdbc.update("""
                insert into schedule_events(user_id,timetable_id,kind,title,recurrence,starts_at,ends_at,
                    timezone,created_at,updated_at)
                values (?,?,'CLASS','초안 수업','ONCE','2099-01-05 00:00Z','2099-01-05 01:30Z',
                    'Asia/Seoul',now(),now())
                """, owner, draft);
        personal(mate, "2099-01-05 01:00Z", "2099-01-05 01:30Z");

        try (var client = HttpClient.newHttpClient()) {
            String base = "/api/v1/rooms/" + room + "/meetings";
            var created = post(client, base, owner, UUID.randomUUID().toString(),
                    Map.of("expectedMemberIds", List.of("" + ownerMember, "" + mateMember)));
            assertThat(created.statusCode()).isEqualTo(201);
            String meeting = json.readTree(created.body()).get("id").asString();
            String path = base + "/" + meeting + "/candidate-searches";
            var search = Map.of("from", "2099-01-05T09:00:00+09:00", "to", "2099-01-05T10:30:00+09:00",
                    "durationMinutes", 90, "dayStart", "09:00", "dayEnd", "11:00", "includeWeekends", true);
            String key = UUID.randomUUID().toString();
            Instant before = Instant.now();
            var response = post(client, path, owner, key, search);
            assertThat(response.statusCode()).isEqualTo(200);
            var found = json.readTree(response.body());
            assertThat(found.size()).isEqualTo(1);
            assertThat(found.get(0).get("relaxation").asString()).isEqualTo("SHORTEN");
            assertThat(Instant.parse(found.get(0).get("startsAt").asString())).isEqualTo(Instant.parse("2099-01-05T00:00:00Z"));
            assertThat(Instant.parse(found.get(0).get("endsAt").asString())).isEqualTo(Instant.parse("2099-01-05T01:00:00Z"));
            Instant expires = Instant.parse(found.get(0).get("expiresAt").asString());
            assertThat(expires).isBetween(before.plusSeconds(86400), Instant.now().plusSeconds(86400));
            assertThat(json.readTree(post(client, path, owner, key, search).body())).isEqualTo(found);
            assertThat(jdbc.queryForObject("select count(*) from meeting_candidates where meeting_id=?",
                    Long.class, Long.parseLong(meeting))).isEqualTo(1L);

            var shorter = Map.of("from", "2099-01-05T09:00:00+09:00", "to", "2099-01-05T10:30:00+09:00",
                    "durationMinutes", 30, "dayStart", "09:00", "dayEnd", "11:00", "includeWeekends", true);
            assertThat(post(client, path, owner, key, shorter).statusCode()).isEqualTo(409);
            var none = json.readTree(post(client, path, owner, UUID.randomUUID().toString(), shorter).body());
            assertThat(none.get(0).get("relaxation").asString()).isEqualTo("NONE");

            personal(mate, "2099-01-05 00:00Z", "2099-01-05 00:30Z");
            var lateSearch = Map.of("from", "2099-01-05T09:00:00+09:00", "to", "2099-01-05T10:00:00+09:00",
                    "durationMinutes", 60, "dayStart", "09:00", "dayEnd", "11:00", "includeWeekends", true);
            var late = json.readTree(post(client, path, owner, UUID.randomUUID().toString(), lateSearch).body());
            assertThat(late.get(0).get("relaxation").asString()).isEqualTo("LATE_JOIN");
            assertThat(late.get(0).get("lateMemberId").asString()).isEqualTo(Long.toString(mateMember));
            assertThat(Instant.parse(late.get(0).get("lateJoinAt").asString())).isEqualTo(Instant.parse("2099-01-05T00:30:00Z"));

            personal(owner, "2099-01-05 00:00Z", "2099-01-05 01:30Z");
            personal(mate, "2099-01-05 00:30Z", "2099-01-05 01:00Z");
            var empty = post(client, path, owner, UUID.randomUUID().toString(), lateSearch);
            assertThat(json.readTree(empty.body()).size()).isZero();
            assertThat(post(client, path, outsider, UUID.randomUUID().toString(), search).statusCode()).isEqualTo(403);
            assertThat(post(client, "/api/v1/rooms/" + otherRoom + "/meetings/" + meeting + "/candidate-searches",
                    outsider, UUID.randomUUID().toString(), search).statusCode()).isEqualTo(404);
            var invalid = Map.of("from", "2099-01-05T09:00:00+09:00", "to", "2099-01-05T10:00:00+09:00",
                    "durationMinutes", 45, "dayStart", "09:00", "dayEnd", "11:00", "includeWeekends", true);
            assertThat(post(client, path, owner, UUID.randomUUID().toString(), invalid).statusCode()).isEqualTo(400);
        }
    }

    @Test
    void confirmedClassesBlockSlotsAndCandidatesExpireAtTheirStart() throws Exception {
        long owner = users.signIn("confirmed-" + UUID.randomUUID(), "방장");
        long room = room(owner);
        long member = jdbc.queryForObject("select id from room_members where room_id=? and user_id=?",
                Long.class, room, owner);
        jdbc.update("update rooms set is_demo=true, demo_clock_at='2099-01-04 23:00Z' where id=?", room);
        long timetable = jdbc.queryForObject("""
                insert into timetables(user_id,version,state,confirmed_at,created_at,updated_at)
                values (?,1,'CONFIRMED',now(),now(),now()) returning id
                """, Long.class, owner);
        jdbc.update("""
                insert into schedule_events(user_id,timetable_id,kind,title,recurrence,starts_at,ends_at,
                    timezone,created_at,updated_at)
                values (?,?,'CLASS','확정 수업','ONCE','2099-01-05 00:00Z','2099-01-05 00:30Z',
                    'Asia/Seoul',now(),now())
                """, owner, timetable);
        try (var client = HttpClient.newHttpClient()) {
            String base = "/api/v1/rooms/" + room + "/meetings";
            var created = post(client, base, owner, UUID.randomUUID().toString(),
                    Map.of("expectedMemberIds", List.of("" + member)));
            String meeting = json.readTree(created.body()).get("id").asString();
            var request = Map.of("from", "2099-01-05T09:00:00+09:00", "to", "2099-01-05T10:00:00+09:00",
                    "durationMinutes", 30, "dayStart", "09:00", "dayEnd", "10:00", "includeWeekends", true);
            var response = post(client, base + "/" + meeting + "/candidate-searches", owner,
                    UUID.randomUUID().toString(), request);
            assertThat(response.statusCode()).isEqualTo(200);
            var candidates = json.readTree(response.body());
            assertThat(candidates.size()).isEqualTo(1);
            assertThat(candidates.get(0).get("startsAt").asString()).isEqualTo("2099-01-05T00:30:00Z");
            assertThat(candidates.get(0).get("expiresAt").asString()).isEqualTo("2099-01-05T00:30:00Z");

            var longRange = Map.of("from", "2099-01-05T09:00:00+09:00", "to", "2100-01-08T10:00:00+09:00",
                    "durationMinutes", 30, "dayStart", "09:00", "dayEnd", "11:00", "includeWeekends", true);
            var extended = post(client, base + "/" + meeting + "/candidate-searches", owner,
                    UUID.randomUUID().toString(), longRange);
            assertThat(extended.statusCode()).isEqualTo(200);
            assertThat(json.readTree(extended.body()).size()).isEqualTo(3);
        }
    }

    private void personal(long user, String start, String end) {
        jdbc.update("""
                insert into schedule_events(user_id,kind,title,recurrence,starts_at,ends_at,timezone,created_at,updated_at)
                values (?,'WORK','개인 일정','ONCE',?::timestamptz,?::timestamptz,'Asia/Seoul',now(),now())
                """, user, start, end);
    }

    private long room(long owner) {
        return Long.parseLong(rooms.create(owner, UUID.randomUUID().toString(),
                new RoomInput("후보 검색 방", OffsetDateTime.parse("2100-01-01T00:00:00Z"),
                        "Asia/Seoul", "방장별명", true, true)).body().id());
    }

    private HttpResponse<String> post(HttpClient client, String path, long user, String key, Object body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + tokens.issue(user).accessToken())
                .header("Idempotency-Key", key).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
