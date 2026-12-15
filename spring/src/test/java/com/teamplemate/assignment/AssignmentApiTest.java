package com.teamplemate.assignment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = "teamplemate.assignment.auto-start=false")
@AutoConfigureMockMvc
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class AssignmentApiTest {
    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService rooms;
    @Autowired FakeCurrentMemberPort members;
    @Autowired FakeRoomClockPort clock;
    private long userId;
    private long roomId;

    @BeforeEach
    void setup() {
        clock.clear();
        members.clear();
        userId = users.signIn("assignment-api-" + UUID.randomUUID(), "과제 방장");
        roomId = Long.parseLong(rooms.create(userId, UUID.randomUUID().toString(), new RoomInput("과제 테스트",
                OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장", true, true)).body().id());
        members.signIn(roomId, 100L, true);
        clock.setRoomNow(roomId, NOW);
        clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
    }

    @Test
    void importsConfirmsAndChecksRubricReadiness() throws Exception {
        String key = UUID.randomUUID().toString();
        String importBody = """
                {"sourceText":"프로젝트 과제 안내문"}
                """;
        var accepted = mvc.perform(post("/api/v1/rooms/{roomId}/assignment-imports", roomId)
                        .header("Authorization", bearer()).header("Idempotency-Key", key).contentType("application/json").content(importBody))
                .andExpect(status().isAccepted()).andReturn().getResponse();
        var acceptedJson = json.readTree(accepted.getContentAsString());
        assertThat(acceptedJson.get("status").asString()).isEqualTo("QUEUED");
        String assignmentId = jdbc.queryForObject("SELECT id::text FROM assignments WHERE room_id = ?", String.class, roomId);
        mvc.perform(get("/api/v1/jobs/{jobId}", acceptedJson.get("jobId").asString()).header("Authorization", bearer()))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.kind").value("ASSIGNMENT_PARSE"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.resourceType").value("ASSIGNMENT"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.resourceId").value(assignmentId));

        var assignment = mvc.perform(get("/api/v1/rooms/{roomId}/assignment", roomId).header("Authorization", bearer()))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(json.readTree(assignment.getContentAsString()).get("id").asString()).isEqualTo(assignmentId);
        assertThat(json.readTree(assignment.getContentAsString()).get("state").asString()).isEqualTo("DRAFT");

        String confirmBody = """
                {"version":1,"title":"팀 프로젝트","goal":"사용자 문제를 해결한다","deadlineAt":"2027-01-01T00:00:00Z",
                 "intermediateDeadlines":[{"title":"초안 제출","dueAt":"2026-12-25T09:00:00+09:00"}],
                 "deliverables":[{"title":"보고서","description":"최종 보고서"}],
                 "rubricItems":[{"title":"문제 정의","points":20,"criteria":"근거를 제시한다"}]}
                """;
        mvc.perform(put("/api/v1/rooms/{roomId}/assignment/confirmation", roomId)
                        .header("Authorization", bearer()).header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType("application/json").content(confirmBody))
                .andExpect(status().isConflict());
        jdbc.update("UPDATE jobs SET status = 'FAILED', error_code = 'EXTRACTION_FAILED', finished_at = now() WHERE id = ?",
                Long.parseLong(acceptedJson.get("jobId").asString()));
        var confirmed = mvc.perform(put("/api/v1/rooms/{roomId}/assignment/confirmation", roomId)
                        .header("Authorization", bearer()).header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType("application/json").content(confirmBody))
                .andExpect(status().isOk()).andReturn().getResponse();
        var confirmedJson = json.readTree(confirmed.getContentAsString());
        assertThat(confirmedJson.get("state").asString()).isEqualTo("CONFIRMED");
        assertThat(confirmedJson.get("confirmed").get("rubricItems").get(0).get("id").asString()).isNotBlank();
        assertThat(jdbc.queryForObject("SELECT deadline_at FROM rooms WHERE id = ?", java.time.OffsetDateTime.class, roomId).toInstant())
                .isEqualTo(Instant.parse("2027-01-01T00:00:00Z"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM milestones WHERE assignment_id = ?", Integer.class,
                Long.parseLong(assignmentId))).isEqualTo(1);

        var readiness = mvc.perform(post("/api/v1/rooms/{roomId}/readiness-checks", roomId)
                        .header("Authorization", bearer()).header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(json.readTree(readiness.getContentAsString()).get("items").get(0).get("status").asString())
                .isEqualTo("EMPTY");
        var latest = mvc.perform(get("/api/v1/rooms/{roomId}/readiness", roomId).header("Authorization", bearer()))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(json.readTree(latest.getContentAsString()).get("checkedAt").asString()).isEqualTo(NOW.toString());
    }

    private String bearer() { return "Bearer " + tokens.issue(userId).accessToken(); }
}
