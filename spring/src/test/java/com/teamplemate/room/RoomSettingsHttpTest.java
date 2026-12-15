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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestConfig.class)
class RoomSettingsHttpTest {
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService creation;
    @Autowired JsonMapper json;

    @Test
    void ownerUpdatesSettingsAndDeadlineMarksPlanForRecalculation() throws Exception {
        long owner = user(); long outsider = user(); long member = user(); long room = room(owner);
        membership(room, member);
        String path = "/api/v1/rooms/" + room;
        try (var http = HttpClient.newHttpClient()) {
            var denied = patch(http, path, outsider, "{\"version\":1,\"name\":\"침입\"}");
            assertThat(denied.statusCode()).isEqualTo(403);
            assertThat(patch(http, path, member, "{\"version\":1,\"name\":\"팀원 변경\"}").statusCode()).isEqualTo(403);
            var changed = patch(http, path, owner, """
                    {"version":1,"name":"변경한 방","deadlineAt":"2027-02-01T10:00:00+09:00",
                     "complaintBatchTime":"22:30"}
                    """);
            assertThat(changed.statusCode()).isEqualTo(200);
            assertThat(changed.headers().firstValue("Cache-Control")).contains("no-store");
            var body = json.readTree(changed.body());
            assertThat(body.get("id").asString()).isEqualTo(Long.toString(room));
            assertThat(body.get("name").asString()).isEqualTo("변경한 방");
            assertThat(body.get("deadlineAt").asString()).isEqualTo("2027-02-01T01:00:00Z");
            assertThat(body.get("complaintBatchTime").asString()).isEqualTo("22:30");
            assertThat(body.get("version").asInt()).isEqualTo(2);
            assertThat(body.has("planRecalcRequired")).isFalse();
            var row = jdbc.queryForMap("SELECT name, deadline_at, complaint_batch_time, plan_recalc_required FROM rooms WHERE id = ?", room);
            assertThat(row.get("plan_recalc_required")).isEqualTo(true);
            assertThat(patch(http, path, owner, "{\"version\":1,\"name\":\"이전\"}").statusCode()).isEqualTo(409);
            assertThat(patch(http, path, owner, "{\"version\":2}").statusCode()).isEqualTo(200);
            assertThat(jdbc.queryForObject("SELECT version FROM rooms WHERE id = ?", Integer.class, room)).isEqualTo(2);
            assertThat(json.readTree(get(http, path, owner).body()).get("name").asString()).isEqualTo("변경한 방");
        }
    }

    @Test
    void rejectsInvalidInputAndSerializesConcurrentVersions() throws Exception {
        long owner = user(); long room = room(owner);
        String path = "/api/v1/rooms/" + room;
        try (var http = HttpClient.newHttpClient()) {
            for (String input : new String[]{"{}", "{", "{\"version\":null}",
                    "{\"version\":1,\"name\":null}", "{\"version\":1,\"name\":\" \"}",
                    "{\"version\":1,\"unexpected\":true}", "{\"version\":1,\"version\":1}",
                    "{\"version\":1,\"complaintBatchTime\":\"25:00\"}",
                    "{\"version\":1,\"deadlineAt\":\"2020-01-01T00:00:00Z\"}"}) {
                assertThat(patch(http, path, owner, input).statusCode()).isEqualTo(400);
            }
            assertThat(jdbc.queryForObject("SELECT version FROM rooms WHERE id = ?", Integer.class, room)).isEqualTo(1);
            try (var pool = Executors.newFixedThreadPool(2)) {
                var gate = new CountDownLatch(1);
                var first = pool.submit(() -> { gate.await(); return patch(http, path, owner, "{\"version\":1,\"name\":\"첫 변경\"}").statusCode(); });
                var second = pool.submit(() -> { gate.await(); return patch(http, path, owner, "{\"version\":1,\"name\":\"둘째 변경\"}").statusCode(); });
                gate.countDown();
                assertThat(java.util.List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                        .containsExactlyInAnyOrder(200, 409);
            }
            assertThat(jdbc.queryForObject("SELECT plan_recalc_required FROM rooms WHERE id = ?", Boolean.class, room)).isFalse();
        }
    }

    private void membership(long room, long user) {
        jdbc.update("""
                INSERT INTO room_members(room_id,user_id,nickname,role,status,schedule_consent_at,
                  contribution_notice_at,joined_at,created_at,updated_at)
                VALUES (?, ?, '팀원별명', 'MEMBER', 'ACTIVE', now(), now(), now(), now(), now())
                """, room, user);
    }
    private long user() { return users.signIn("settings-" + UUID.randomUUID(), "시험사용자"); }
    private long room(long user) {
        return Long.parseLong(creation.create(user, UUID.randomUUID().toString(),
                new RoomInput("원래 방", OffsetDateTime.parse("2027-01-01T00:00:00Z"),
                        "Asia/Seoul", "방장별명", true, true)).body().id());
    }
    private HttpResponse<String> patch(HttpClient http, String path, long user, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + tokens.issue(user).accessToken())
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
    private HttpResponse<String> get(HttpClient http, String path, long user) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + tokens.issue(user).accessToken()).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
