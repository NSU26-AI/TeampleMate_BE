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
class MeetingCoordinationCreateHttpTest {
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired RoomCreationService rooms;
    @Autowired AccessTokens tokens;
    @Autowired JsonMapper json;

    @Test
    void memberCreatesDraftWithAgendaAndParticipantsAndRetriesSafely() throws Exception {
        long owner = user();
        long mate = user();
        long left = user();
        long outsider = user();
        long room = room(owner);
        long ownerMember = jdbc.queryForObject("select id from room_members where room_id = ? and user_id = ?",
                Long.class, room, owner);
        long mateMember = member(room, mate, "팀원별명", "ACTIVE");
        long leftMember = member(room, left, "퇴장별명", "LEFT");
        long otherRoom = room(outsider);
        long otherMember = jdbc.queryForObject("select id from room_members where room_id = ? and user_id = ?",
                Long.class, otherRoom, outsider);
        String path = "/api/v1/rooms/" + room + "/meetings";
        String body = "{\"agendaItems\":[\"발표 준비\",\"역할 정리\"],\"expectedMemberIds\":[\""
                + ownerMember + "\",\"" + mateMember + "\"]}";
        String key = UUID.randomUUID().toString();
        try (var http = HttpClient.newHttpClient()) {
            var created = post(http, path, owner, key, body);
            assertThat(created.statusCode()).isEqualTo(201);
            var meeting = json.readTree(created.body());
            assertThat(meeting.get("roomId").asString()).isEqualTo(Long.toString(room));
            assertThat(meeting.get("status").asString()).isEqualTo("DRAFT");
            assertThat(meeting.get("version").asInt()).isGreaterThanOrEqualTo(1);
            assertThat(meeting.get("startsAt").isNull()).isTrue();
            assertThat(meeting.get("agendaItems").size()).isEqualTo(2);
            assertThat(meeting.get("agendaItems").get(0).get("sourceKind").asString()).isEqualTo("MANUAL");
            long meetingId = Long.parseLong(meeting.get("id").asString());
            assertThat(jdbc.queryForList("select member_id from meeting_participants where meeting_id = ? order by id",
                    Long.class, meetingId)).containsExactly(ownerMember, mateMember);
            assertThat(jdbc.queryForObject("select phase from rooms where id = ?", String.class, room))
                    .isEqualTo("SCHEDULING");

            var replay = post(http, path, owner, key, body);
            assertThat(replay.statusCode()).isEqualTo(201);
            assertThat(json.readTree(replay.body())).isEqualTo(meeting);
            var changed = post(http, path, owner, key, "{\"expectedMemberIds\":[\"" + ownerMember + "\"]}");
            assertThat(changed.statusCode()).isEqualTo(409);
            assertThat(json.readTree(changed.body()).get("code").asString()).isEqualTo("IDEMPOTENCY_KEY_REUSED");

            assertThat(post(http, path, mate, UUID.randomUUID().toString(), body).statusCode()).isEqualTo(201);
            assertThat(post(http, path, outsider, UUID.randomUUID().toString(), body).statusCode()).isEqualTo(403);
            for (String invalid : new String[] {
                    "{\"expectedMemberIds\":[\"" + ownerMember + "\",\"" + ownerMember + "\"]}",
                    "{\"expectedMemberIds\":[\"0\"]}", "{}",
                    "{\"expectedMemberIds\":[\"9223372036854775808\"]}",
                    "{\"expectedMemberIds\":[],\"unexpected\":true}",
                    "{\"expectedMemberIds\":[],\"agendaItems\":[\"\"]}"}) {
                assertThat(post(http, path, owner, UUID.randomUUID().toString(), invalid).statusCode()).isEqualTo(400);
            }
            for (long invalid : new long[] {leftMember, otherMember, Long.MAX_VALUE}) {
                var rejected = post(http, path, owner, UUID.randomUUID().toString(),
                        "{\"expectedMemberIds\":[\"" + invalid + "\"]}");
                assertThat(rejected.statusCode()).isEqualTo(404);
            }
            assertThat(post(http, path, owner, null, body).statusCode()).isEqualTo(400);
            assertThat(jdbc.queryForObject("select count(*) from meetings where room_id = ?", Long.class, room))
                    .isEqualTo(2L);
        }
    }

    private long user() { return users.signIn("meeting-create-" + UUID.randomUUID(), "테스트유저"); }

    private long room(long owner) {
        return Long.parseLong(rooms.create(owner, UUID.randomUUID().toString(),
                new RoomInput("회의 조율 방", OffsetDateTime.parse("2099-01-01T00:00:00Z"),
                        "Asia/Seoul", "방장별명", true, true)).body().id());
    }

    private long member(long room, long user, String nickname, String status) {
        return jdbc.queryForObject("""
                insert into room_members(room_id, user_id, nickname, role, status, schedule_consent_at,
                  contribution_notice_at, joined_at, created_at, updated_at)
                values (?, ?, ?, 'MEMBER', ?, now(), now(), now(), now(), now()) returning id
                """, Long.class, room, user, nickname, status);
    }

    private HttpResponse<String> post(HttpClient client, String path, long user, String key, String body)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + tokens.issue(user).accessToken())
                .header("Content-Type", "application/json");
        if (key != null) request.header("Idempotency-Key", key);
        return client.send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
