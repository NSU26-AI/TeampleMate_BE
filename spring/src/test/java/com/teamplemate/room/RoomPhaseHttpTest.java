package com.teamplemate.room;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.entity.Room;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.time.OffsetDateTime;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Import(PostgresTestConfig.class)
class RoomPhaseHttpTest {
    @LocalServerPort int port;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService creation;
    long owner;
    long member;
    long room;
    int version;

    @BeforeEach
    void setup() {
        owner = user();
        member = user();
        room = Long.parseLong(creation.create(owner, UUID.randomUUID().toString(), new RoomInput(
                "단계 전환 방", OffsetDateTime.parse("2099-01-01T00:00:00Z"), "Asia/Seoul", "방장별명", true, true))
                .body().id());
        jdbc.update("""
                INSERT INTO room_members(room_id,user_id,nickname,role,status,schedule_consent_at,
                    contribution_notice_at,joined_at,created_at,updated_at)
                VALUES (?,?,'팀원별명','MEMBER','ACTIVE',now(),now(),now(),now(),now())
                """, room, member);
        version = jdbc.queryForObject("SELECT version FROM rooms WHERE id = ?", Integer.class, room);
    }

    @Test
    void ownerMovesOneStepAtATimeAndClosedIsTerminal() throws Exception {
        int current = version;
        for (var phase : Room.Phase.values()) {
            if (phase == Room.Phase.PLANNING) continue;
            request(owner, current, phase.name()).andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value(Long.toString(room)))
                    .andExpect(jsonPath("$.phase").value(phase.name()))
                    .andExpect(jsonPath("$.version").value(current + 1));
            current++;
        }
        request(owner, current, "PLANNING").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE"));
        assertThat(jdbc.queryForObject("SELECT phase FROM rooms WHERE id = ?", String.class, room))
                .isEqualTo("CLOSED");
    }

    @Test
    void rejectsOtherMembersSkipsRepeatsBackwardsAndStaleVersions() throws Exception {
        request(member, version, "SCHEDULING").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        request(owner, version, "PROCESSING").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE"));
        request(owner, version, "PLANNING").andExpect(status().isConflict());
        request(owner, version, "SCHEDULING").andExpect(status().isOk());
        request(owner, version, "MEETING_SCHEDULED").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
        request(owner, version + 1, "PLANNING").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"version\":0,\"phase\":\"SCHEDULING\"}",
            "{\"version\":1,\"phase\":\"UNKNOWN\"}", "{\"version\":1,\"phase\":null}",
            "{\"version\":1,\"phase\":\"SCHEDULING\",\"force\":true}"})
    void invalidBodiesAreRejected(String body) throws Exception {
        mvc.perform(put("/api/v1/rooms/{room}/phase", room)
                .header("Authorization", "Bearer " + tokens.issue(owner).accessToken())
                .contentType("application/json").content(body))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        assertThat(jdbc.queryForObject("SELECT phase FROM rooms WHERE id = ?", String.class, room))
                .isEqualTo("PLANNING");
    }

    @Test
    void concurrentRequestsHaveOneWinner() throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Integer> call = () -> {
                barrier.await(10, TimeUnit.SECONDS);
                return request(owner, version, "SCHEDULING").andReturn().getResponse().getStatus();
            };
            var first = executor.submit(call);
            var second = executor.submit(call);
            assertThat(java.util.List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
    }

    @Test
    void actualHttpRequestUpdatesRoomAndReturnsNewVersion() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/rooms/" + room + "/phase"))
                    .header("Authorization", "Bearer " + tokens.issue(owner).accessToken())
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(
                            java.util.Map.of("version", version, "phase", "SCHEDULING")))).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            var body = json.readTree(response.body());
            assertThat(body.get("phase").asString()).isEqualTo("SCHEDULING");
            assertThat(body.get("version").asInt()).isEqualTo(version + 1);
        }
    }

    @Test
    void unauthenticatedRequestIsRejected() throws Exception {
        mvc.perform(put("/api/v1/rooms/{room}/phase", room).contentType("application/json")
                .content("{\"version\":1,\"phase\":\"SCHEDULING\"}"))
                .andExpect(status().isUnauthorized());
    }

    private long user() { return users.signIn("phase-" + UUID.randomUUID(), "사용자"); }

    private ResultActions request(long user, int version, String phase) throws Exception {
        return mvc.perform(put("/api/v1/rooms/{room}/phase", room)
                .header("Authorization", "Bearer " + tokens.issue(user).accessToken())
                .contentType("application/json").content(json.writeValueAsString(
                        java.util.Map.of("version", version, "phase", phase))));
    }
}
