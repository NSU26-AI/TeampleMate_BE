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
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestConfig.class)
class MeetingDetailHttpTest {
    @LocalServerPort int port;
    @Autowired UserService users;
    @Autowired RoomCreationService rooms;
    @Autowired AccessTokens tokens;
    @Autowired JsonMapper json;

    @Test
    void readsCurrentMeetingAndHidesMeetingsFromOtherRooms() throws Exception {
        long owner = users.signIn("meeting-detail-" + UUID.randomUUID(), "방장");
        long outsider = users.signIn("meeting-detail-" + UUID.randomUUID(), "외부인");
        long room = room(owner);
        long otherRoom = room(outsider);
        String base = "/api/v1/rooms/" + room + "/meetings";
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + base))
                    .header("Authorization", "Bearer " + tokens.issue(owner).accessToken())
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"expectedMemberIds\":[],\"agendaItems\":[\"발표\"]}"))
                    .build();
            var created = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(created.statusCode()).isEqualTo(201);
            var expected = json.readTree(created.body());
            String id = expected.get("id").asString();
            var detail = get(client, base + "/" + id, owner);
            assertThat(detail.statusCode()).isEqualTo(200);
            assertThat(json.readTree(detail.body())).isEqualTo(expected);
            assertThat(get(client, base + "/" + id, outsider).statusCode()).isEqualTo(403);
            assertThat(get(client, "/api/v1/rooms/" + otherRoom + "/meetings/" + id, outsider).statusCode())
                    .isEqualTo(404);
            assertThat(get(client, base + "/9223372036854775807", owner).statusCode()).isEqualTo(404);
        }
    }

    private long room(long owner) {
        return Long.parseLong(rooms.create(owner, UUID.randomUUID().toString(),
                new RoomInput("회의 상세 방", OffsetDateTime.parse("2099-01-01T00:00:00Z"),
                        "Asia/Seoul", "방장별명", true, true)).body().id());
    }

    private HttpResponse<String> get(HttpClient client, String path, long user) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + tokens.issue(user).accessToken()).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
