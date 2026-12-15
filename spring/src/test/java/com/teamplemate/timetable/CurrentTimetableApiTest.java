package com.teamplemate.timetable;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Import(PostgresTestConfig.class)
class CurrentTimetableApiTest {
    private static final String PATH = "/api/v1/users/me/timetables/current";
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired JsonMapper json;
    @LocalServerPort int port;
    private long user;
    private long other;

    @BeforeEach
    void setup() {
        user = users.signIn("current-owner-" + UUID.randomUUID(), "시간표본인");
        other = users.signIn("current-other-" + UUID.randomUUID(), "다른사람");
    }

    @Test
    void returnsOnlyLatestConfirmedVersionAndItsStoredClasses() throws Exception {
        long old = timetable(user, 1, "ARCHIVED");
        long current = timetable(user, 2, "CONFIRMED");
        long draft = timetable(user, 3, "DRAFT");
        long foreign = timetable(other, 1, "CONFIRMED");
        event(old, user, "이전 수업", 1, "09:00", "10:00");
        long friday = event(current, user, "금요일 수업", 5, "11:00", "12:00");
        long monday = event(current, user, "월요일 수업", 1, "09:00", "10:00");
        event(draft, user, "미확정 수업", 2, "10:00", "11:00");
        event(foreign, other, "다른 사용자 수업", 3, "10:00", "11:00");
        var before = jdbc.queryForList("SELECT * FROM timetables WHERE user_id = ? ORDER BY id", user);
        var eventsBefore = jdbc.queryForList("SELECT * FROM schedule_events WHERE user_id = ? ORDER BY id", user);
        var result = request(user).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(Long.toString(current)))
                .andExpect(jsonPath("$.state").value("CONFIRMED")).andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.events.length()").value(2))
                .andExpect(jsonPath("$.events[0].id").value(Long.toString(monday)))
                .andExpect(jsonPath("$.events[1].id").value(Long.toString(friday)))
                .andExpect(jsonPath("$.events[0].kind").value("CLASS"))
                .andExpect(jsonPath("$.events[0].timezone").value("Asia/Seoul"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().exists("X-Request-Id")).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(result).size()).isEqualTo(4);
        assertThat(result).doesNotContain("이전 수업", "미확정 수업", "다른 사용자 수업", "parsedResult", "sourceFileId");
        assertThat(request(user).andReturn().getResponse().getContentAsString()).isEqualTo(result);
        assertThat(mvc.perform(get("/api/v1/users/me/timetables/" + current).header("Authorization", bearer(user)))
                .andReturn().getResponse().getContentAsString()).isEqualTo(result);
        assertThat(jdbc.queryForList("SELECT * FROM timetables WHERE user_id = ? ORDER BY id", user)).isEqualTo(before);
        assertThat(jdbc.queryForList("SELECT * FROM schedule_events WHERE user_id = ? ORDER BY id", user)).isEqualTo(eventsBefore);
    }

    @Test
    void noConfirmedTimetableReturnsSpecificNotFoundEvenWithOtherVersions() throws Exception {
        timetable(user, 1, "ARCHIVED"); timetable(user, 2, "DRAFT"); timetable(other, 1, "CONFIRMED");
        error(request(user), 404, "TIMETABLE_NOT_FOUND");
        request(other).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("CONFIRMED"));
    }

    @Test
    void emptyAccountAndOnlyOtherUsersConfirmedAreNotFound() throws Exception {
        timetable(other, 1, "CONFIRMED");
        error(request(user), 404, "TIMETABLE_NOT_FOUND");
        timetable(user, 1, "DRAFT"); timetable(user, 2, "ARCHIVED");
        error(mvc.perform(get(PATH).header("Authorization", bearer(user)).header("X-User-Id", other)
                .param("userId", Long.toString(other))), 404, "TIMETABLE_NOT_FOUND");
    }

    @Test
    void ifLegacyDataHasSeveralConfirmedVersionsReturnsHighestVersion() throws Exception {
        timetable(user, 1, "CONFIRMED"); long latest = timetable(user, 3, "CONFIRMED");
        timetable(user, 4, "DRAFT");
        request(user).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(Long.toString(latest)))
                .andExpect(jsonPath("$.events").isEmpty());
    }

    @Test
    void authenticationAndWithdrawnAccountsAreRejected() throws Exception {
        error(mvc.perform(get(PATH)), 401, "UNAUTHENTICATED");
        error(mvc.perform(get(PATH).header("Authorization", "Bearer invalid")), 401, "UNAUTHENTICATED");
        error(request(Long.MAX_VALUE), 401, "UNAUTHENTICATED");
        timetable(user, 1, "CONFIRMED");
        jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", user);
        error(request(user), 401, "UNAUTHENTICATED");
    }

    @Test
    void realHttpUsesCurrentRouteAndReturnsContractOrSpecificError() throws Exception {
        long current = timetable(user, 1, "CONFIRMED");
        event(current, user, "자료구조", 2, "13:00", "14:30");
        try (var http = HttpClient.newHttpClient()) {
            var own = http.send(httpRequest(user), HttpResponse.BodyHandlers.ofString());
            assertThat(own.statusCode()).isEqualTo(200);
            assertThat(own.headers().firstValue("Cache-Control")).contains("no-store");
            assertThat(json.readTree(own.body()).get("id").asString()).isEqualTo(Long.toString(current));
            var missing = http.send(httpRequest(other), HttpResponse.BodyHandlers.ofString());
            assertThat(missing.statusCode()).isEqualTo(404);
            assertThat(json.readTree(missing.body()).get("code").asString()).isEqualTo("TIMETABLE_NOT_FOUND");
        }
    }

    private long timetable(long owner, int version, String state) {
        return jdbc.queryForObject("""
                INSERT INTO timetables(user_id, version, state, created_at, updated_at)
                VALUES (?, ?, ?, now(), now()) RETURNING id
                """, Long.class, owner, version, state);
    }
    private long event(long timetable, long owner, String title, int day, String start, String end) {
        return jdbc.queryForObject("""
                INSERT INTO schedule_events(user_id, timetable_id, kind, title, recurrence, day_of_week,
                    start_time, end_time, timezone, created_at, updated_at)
                VALUES (?, ?, 'CLASS', ?, 'WEEKLY', ?, ?::time, ?::time, 'Asia/Seoul', now(), now()) RETURNING id
                """, Long.class, owner, timetable, title, day, start, end);
    }
    private String bearer(long owner) { return "Bearer " + tokens.issue(owner).accessToken(); }
    private ResultActions request(long owner) throws Exception { return mvc.perform(get(PATH).header("Authorization", bearer(owner))); }
    private HttpRequest httpRequest(long owner) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + PATH)).timeout(Duration.ofSeconds(5))
                .header("Authorization", bearer(owner)).GET().build();
    }
    private void error(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.requestId").isString()).andExpect(jsonPath("$.fieldErrors").isArray());
    }
}
