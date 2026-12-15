package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.entity.AgentRun;
import com.teamplemate.agentrun.entity.RunVisibility;
import com.teamplemate.agentrun.repository.AgentRunRepository;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestConfig.class)
@TestPropertySource(properties = {
        "teamplemate.internal.service-token=meeting-slots-test-token",
        "teamplemate.vote.close-cron=-"
})
class MeetingSlotsToolHttpTest {
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired RoomCreationService rooms;
    @Autowired AccessTokens tokens;
    @Autowired AgentRunRepository runs;
    @Autowired JsonMapper json;
    long owner;
    long room;
    long meeting;
    long run;

    @BeforeEach
    void setup() throws Exception {
        owner = users.signIn("slots-tool-" + UUID.randomUUID(), "방장");
        room = Long.parseLong(rooms.create(owner, UUID.randomUUID().toString(),
                new RoomInput("회의 후보 방", OffsetDateTime.parse("2100-01-01T00:00:00Z"),
                        "Asia/Seoul", "방장별명", true, true)).body().id());
        long member = jdbc.queryForObject("select id from room_members where room_id=? and user_id=?",
                Long.class, room, owner);
        try (var client = HttpClient.newHttpClient()) {
            var response = send(client, "/api/v1/rooms/" + room + "/meetings",
                    Map.of("expectedMemberIds", List.of(Long.toString(member))),
                    tokens.issue(owner).accessToken(), UUID.randomUUID().toString());
            assertThat(response.statusCode()).isEqualTo(201);
            meeting = Long.parseLong(json.readTree(response.body()).get("id").asString());
        }
        run = run(room);
    }

    @Test
    void searchesReplaysAndChecksRoomRunAndInput() throws Exception {
        String key = UUID.randomUUID().toString();
        var body = request(room, run, meeting, search(60));
        try (var client = HttpClient.newHttpClient()) {
            var response = tool(client, body, "meeting-slots-test-token", key);
            assertThat(response.statusCode()).isEqualTo(200);
            var candidates = json.readTree(response.body());
            assertThat(candidates.size()).isBetween(1, 3);
            assertThat(candidates.get(0).get("relaxation").asString()).isEqualTo("NONE");
            assertThat(candidates.get(0).get("id").asString()).isNotBlank();
            var replay = tool(client, body, "meeting-slots-test-token", key);
            assertThat(replay.statusCode()).isEqualTo(200);
            assertThat(json.readTree(replay.body())).isEqualTo(candidates);
            assertThat(jdbc.queryForObject("select count(*) from meeting_candidates where meeting_id=?",
                    Integer.class, meeting)).isEqualTo(candidates.size());
            assertThat(jdbc.queryForObject("""
                    select count(*) from agent_steps
                    where run_id=? and tool_name='find_meeting_slots' and result_code='OK' and is_write=false
                    """, Integer.class, run)).isEqualTo(2);
            assertThat(tool(client, request(room, run, meeting, search(30)), "meeting-slots-test-token", key)
                    .statusCode()).isEqualTo(409);
            assertThat(tool(client, body, null, key).statusCode()).isEqualTo(401);
            assertThat(tool(client, body, "meeting-slots-test-token", null).statusCode()).isEqualTo(400);
            long invalidRun = run(room);
            assertThat(tool(client, request(room, invalidRun, meeting, search(45)), "meeting-slots-test-token",
                    UUID.randomUUID().toString()).statusCode()).isEqualTo(400);


            long otherUser = users.signIn("slots-other-" + UUID.randomUUID(), "방장");
            long otherRoom = Long.parseLong(rooms.create(otherUser, UUID.randomUUID().toString(),
                    new RoomInput("다른 방", OffsetDateTime.parse("2100-01-01T00:00:00Z"),
                            "Asia/Seoul", "방장별명", true, true)).body().id());
            long otherRun = run(otherRoom);
            assertThat(tool(client, request(room, otherRun, meeting, search(60)), "meeting-slots-test-token",
                    UUID.randomUUID().toString()).statusCode()).isEqualTo(403);
            assertThat(tool(client, request(otherRoom, otherRun, meeting, search(60)), "meeting-slots-test-token",
                    UUID.randomUUID().toString()).statusCode()).isEqualTo(404);
            var invalid = new java.util.HashMap<>(body);
            invalid.put("unexpected", true);
            assertThat(tool(client, invalid, "meeting-slots-test-token",
                    UUID.randomUUID().toString()).statusCode()).isEqualTo(400);
            invalid.remove("unexpected");
            invalid.put("runId", "9223372036854775808");
            assertThat(tool(client, invalid, "meeting-slots-test-token",
                    UUID.randomUUID().toString()).statusCode()).isEqualTo(400);
        }
    }

    private long run(long roomId) {
        return runs.saveAndFlush(AgentRun.queue(roomId, TriggerType.HOURLY, UUID.randomUUID().toString(),
                RunVisibility.TEAM, null)).getId();
    }

    private Map<String, Object> request(long roomId, long runId, long meetingId, Object search) {
        return Map.of("roomId", Long.toString(roomId), "runId", Long.toString(runId),
                "meetingId", Long.toString(meetingId), "search", search);
    }

    private Map<String, Object> search(int duration) {
        return Map.of("from", "2099-01-05T09:00:00+09:00", "to", "2099-01-05T11:00:00+09:00",
                "durationMinutes", duration, "dayStart", "09:00", "dayEnd", "11:00", "includeWeekends", true);
    }

    private HttpResponse<String> tool(HttpClient client, Object body, String token, String key) throws Exception {
        return send(client, "/internal/v1/tools/find_meeting_slots", body, token, key);
    }

    private HttpResponse<String> send(HttpClient client, String path, Object body, String token, String key)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json");
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (key != null) request.header("Idempotency-Key", key);
        return client.send(request.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
