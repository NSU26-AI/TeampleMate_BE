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
class MeetingListHttpTest {
    @LocalServerPort int port;
    @Autowired UserService users;
    @Autowired RoomCreationService rooms;
    @Autowired AccessTokens tokens;
    @Autowired JsonMapper json;

    @Test
    void pagesAreStableAndRestrictedToTheRoom() throws Exception {
        long owner = users.signIn("meeting-list-" + UUID.randomUUID(), "방장");
        long outsider = users.signIn("meeting-list-" + UUID.randomUUID(), "외부인");
        long room = room(owner);
        long otherRoom = room(outsider);
        String path = "/api/v1/rooms/" + room + "/meetings";
        try (var client = HttpClient.newHttpClient()) {
            assertThat(get(client, path, owner).statusCode()).isEqualTo(200);
            String first = create(client, path, owner, "첫 안건");
            String second = create(client, path, owner, "두 번째 안건");
            String third = create(client, path, owner, "세 번째 안건");
            create(client, "/api/v1/rooms/" + otherRoom + "/meetings", outsider, "다른 방 안건");

            var response = get(client, path + "?limit=1", owner);
            assertThat(response.statusCode()).isEqualTo(200);
            var page = json.readTree(response.body());
            assertThat(page.get("items").size()).isEqualTo(1);
            assertThat(page.get("items").get(0).get("id").asString()).isEqualTo(third);
            assertThat(page.get("items").get(0).get("agendaItems").get(0).get("text").asString())
                    .isEqualTo("세 번째 안건");
            String cursor = page.get("nextCursor").asString();
            var next = json.readTree(get(client, path + "?limit=1&cursor=" + cursor, owner).body());
            assertThat(next.get("items").get(0).get("id").asString()).isEqualTo(second);
            var last = json.readTree(get(client, path + "?limit=1&cursor=" + next.get("nextCursor").asString(), owner).body());
            assertThat(last.get("items").get(0).get("id").asString()).isEqualTo(first);
            assertThat(last.get("nextCursor").isNull()).isTrue();
            assertThat(get(client, path + "?cursor=invalid!", owner).statusCode()).isEqualTo(400);
            assertThat(get(client, path + "?limit=0", owner).statusCode()).isEqualTo(400);
            assertThat(get(client, path + "?limit=101", owner).statusCode()).isEqualTo(400);
            assertThat(get(client, path, outsider).statusCode()).isEqualTo(403);
            assertThat(get(client, "/api/v1/rooms/" + otherRoom + "/meetings?cursor=" + cursor, outsider).statusCode())
                    .isEqualTo(400);
        }
    }

    private long room(long owner) {
        return Long.parseLong(rooms.create(owner, UUID.randomUUID().toString(),
                new RoomInput("회의 목록 방", OffsetDateTime.parse("2099-01-01T00:00:00Z"),
                        "Asia/Seoul", "방장별명", true, true)).body().id());
    }

    private String create(HttpClient client, String path, long user, String agenda) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + tokens.issue(user).accessToken())
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"expectedMemberIds\":[],\"agendaItems\":[\"" + agenda + "\"]}"))
                .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(201);
        return json.readTree(response.body()).get("id").asString();
    }

    private HttpResponse<String> get(HttpClient client, String path, long user) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + tokens.issue(user).accessToken()).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
