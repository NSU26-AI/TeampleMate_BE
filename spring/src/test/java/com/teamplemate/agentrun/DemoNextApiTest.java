/*
 * "다음 상황으로"(POST /api/v1/rooms/{roomId}/demo/next, 이슈 #149)의 통합 테스트.
 * 대상: DemoNextController, DemoAdvanceService.next, DemoNextCandidates, DemoClockAdapter, DemoRoomsInitializer.
 * 기준: 계획서(이슈 #149) 2·3절, API A089 권한(OWNER_DEMO)·멱등 규칙, PRD F-17.
 *
 * 준비 방식: DemoAdvanceApiTest와 같다. 방은 실제 RoomCreationService로 만들고 시작 시각은 SQL로 넣는다.
 * 기준 시각: 서울 2026-12-14 10:00(= 01:00Z). 고충 처리 시각은 방 기본값 21:00(= 12:00Z)이다.
 */
package com.teamplemate.agentrun;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.service.DemoRoomsInitializer;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import com.teamplemate.vote.entity.VoteKind;
import com.teamplemate.vote.service.NewVote;
import com.teamplemate.vote.service.VoteService;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = "teamplemate.demo.enabled=true")
@AutoConfigureMockMvc
@Import(PostgresTestConfig.class)
class DemoNextApiTest {

    private static final Instant START = Instant.parse("2026-12-14T01:00:00Z");

    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService creation;
    @Autowired VoteService votes;
    @Autowired DemoRoomsInitializer initializer;

    private long owner;
    private long room;

    @BeforeEach
    void setup() {
        owner = users.signIn("demo-next-" + UUID.randomUUID(), "데모테스트");
        room = demoRoom();
    }

    @Test
    @DisplayName("열린 투표의 마감 시각 다음 정각으로 이동하고 투표가 닫힌다(eventKind=VOTE_CLOSE)")
    void 투표_마감으로_이동하면_투표가_닫힌다() throws Exception {
        // 03:10Z에 마감하는 투표 -> 목표는 04:00Z 정각
        long voteId = openVote(Instant.parse("2026-12-14T03:10:00Z"));

        JsonNode body = ok(next(room, owner, "k1"));

        assertThat(body.get("eventKind").asString()).isEqualTo("VOTE_CLOSE");
        assertThat(OffsetDateTime.parse(body.get("roomNow").asString()).toInstant())
                .isEqualTo(Instant.parse("2026-12-14T04:00:00Z"));
        assertThat(demoClockAt(room)).isEqualTo(Instant.parse("2026-12-14T04:00:00Z"));
        assertThat(jdbc.queryForObject("SELECT status FROM votes WHERE id = ?", String.class, voteId))
                .isNotEqualTo("OPEN");
        // 목표 정각에 HOURLY 실행이 만들어진다(키는 HourlyRunScheduler와 같은 정각 Instant 문자열)
        assertThat(jdbc.queryForList("SELECT trigger_key FROM agent_runs WHERE room_id = ? AND trigger_kind = 'HOURLY'",
                String.class, room)).containsExactly("2026-12-14T04:00:00Z");
        assertThat(body.get("runIds").size()).isEqualTo(1);
        // 정기 점검 실행 1 + 고충 배치 1
        assertThat(body.get("triggerCount").asInt()).isEqualTo(2);
    }

    @Test
    @DisplayName("투표·할 일이 없어도 다음 고충 처리 시각(SCHEDULED_CHECK)으로 이동한다. 후보 없음(null)은 나오지 않는다")
    void 후보가_없어도_정기_점검으로_이동한다() throws Exception {
        JsonNode body = ok(next(room, owner, "none"));

        // 익명성 때문에 SCHEDULED_CHECK는 고충과 무관하게 항상 있다(계획서의 "후보 없음 -> 이동 0"과 다른 점)
        assertThat(body.get("eventKind").asString()).isEqualTo("SCHEDULED_CHECK");
        // 고충 처리 시각 21:00 서울 = 12:00Z
        assertThat(demoClockAt(room)).isEqualTo(Instant.parse("2026-12-14T12:00:00Z"));
    }

    @Test
    @DisplayName("고충이 있는 방과 없는 방의 응답(eventKind, roomNow, triggerCount)이 같다: 방장이 고충 존재를 알 수 없다")
    void 고충_유무와_응답이_무관하다() throws Exception {
        long other = demoRoom();
        long member = ownerMemberOf(other);
        long messageId = jdbc.queryForObject("insert into messages (room_id, sequence, visibility, "
                + "private_member_id, sender_member_id, sender_kind, kind, body, created_at, updated_at) "
                + "values (?, 1, 'PRIVATE', ?, ?, 'MEMBER', 'CHAT', '시험용 원문', now(), now()) returning id",
                Long.class, other, member, member);
        jdbc.update("insert into complaints (room_id, reporter_member_id, source_message_id, status, created_at, "
                + "updated_at) values (?, ?, ?, 'RECEIVED', now(), now())", other, member, messageId);

        JsonNode without = ok(next(room, owner, "same-a"));
        JsonNode with = ok(next(other, owner, "same-b"));

        assertThat(with.get("eventKind")).isEqualTo(without.get("eventKind"));
        assertThat(with.get("roomNow")).isEqualTo(without.get("roomNow"));
        assertThat(with.get("triggerCount")).isEqualTo(without.get("triggerCount"));
    }

    @Test
    @DisplayName("이미 지난 마감의 투표는 후보가 아니라서 VOTE_CLOSE로 가지 않는다")
    void 지난_시각은_후보가_아니다() throws Exception {
        openVote(Instant.parse("2026-12-14T00:30:00Z"));

        assertThat(ok(next(room, owner, "past")).get("eventKind").asString()).isEqualTo("SCHEDULED_CHECK");
    }

    @Test
    @DisplayName("방장이 아닌 팀원은 403이고 시각은 그대로다")
    void 방장이_아니면_403() throws Exception {
        long member = users.signIn("demo-next-m-" + UUID.randomUUID(), "팀원");
        jdbc.update("""
                INSERT INTO room_members(room_id, user_id, nickname, role, status, schedule_consent_at,
                    contribution_notice_at, joined_at, created_at, updated_at)
                VALUES (?, ?, '팀원별명', 'MEMBER', 'ACTIVE', now(), now(), now(), now(), now())
                """, room, member);
        openVote(Instant.parse("2026-12-14T03:10:00Z"));

        next(room, member, "member").andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));

        assertThat(demoClockAt(room)).isEqualTo(START);
    }

    @Test
    @DisplayName("Idempotency-Key가 없으면 400이다")
    void 멱등키가_없으면_400() throws Exception {
        mvc.perform(post("/api/v1/rooms/{roomId}/demo/next", room).header("Authorization", bearer(owner)))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("같은 키로 다시 요청하면 같은 응답이고 이중 이동도 추가 실행도 없다")
    void 같은_키_재요청은_이중_이동이_없다() throws Exception {
        openVote(Instant.parse("2026-12-14T03:10:00Z"));
        JsonNode first = ok(next(room, owner, "same"));

        JsonNode second = ok(next(room, owner, "same"));

        assertThat(second).isEqualTo(first);
        assertThat(demoClockAt(room)).isEqualTo(Instant.parse("2026-12-14T04:00:00Z"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_runs WHERE room_id = ?", Integer.class, room))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("처리 대기 고충이 있으면 다음 고충 처리 시각으로 가되 종류는 SCHEDULED_CHECK로만 나오고 응답에 고충 흔적이 없다")
    void 고충은_정기_점검으로만_드러난다() throws Exception {
        long member = ownerMember();
        long messageId = jdbc.queryForObject("insert into messages (room_id, sequence, visibility, "
                + "private_member_id, sender_member_id, sender_kind, kind, body, created_at, updated_at) "
                + "values (?, 1, 'PRIVATE', ?, ?, 'MEMBER', 'CHAT', '시험용 원문', now(), now()) returning id",
                Long.class, room, member, member);
        jdbc.update("insert into complaints (room_id, reporter_member_id, source_message_id, status, created_at, "
                + "updated_at) values (?, ?, ?, 'RECEIVED', now(), now())", room, member, messageId);

        ResultActions result = next(room, owner, "complaint");
        String raw = result.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode body = json.readTree(raw);

        // 고충 처리 시각 21:00 서울 = 12:00Z
        assertThat(body.get("eventKind").asString()).isEqualTo("SCHEDULED_CHECK");
        assertThat(demoClockAt(room)).isEqualTo(Instant.parse("2026-12-14T12:00:00Z"));
        // 응답 필드는 넷뿐이고 고충·제보자·상태를 암시하는 단어가 없다
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("roomNow", "triggerCount", "runIds", "eventKind");
        assertThat(raw.toLowerCase()).doesNotContain("complaint").doesNotContain("고충").doesNotContain("reporter");
    }

    @Test
    @DisplayName("플래그가 켜져 있으면 일반 방(is_demo=false)도 이동하고 is_demo가 true가 된다")
    void 일반_방도_이동한다() throws Exception {
        long normal = room();
        jdbc.update("UPDATE rooms SET is_demo = false, demo_clock_at = NULL WHERE id = ?", normal);
        // 일반 방은 실제 시각이 기준이라 먼 미래 투표를 만들어 후보로 삼는다
        Instant closes = Instant.now().plusSeconds(3 * 3600L + 600);
        openVoteIn(normal, closes);

        JsonNode body = ok(next(normal, owner, "normal"));

        assertThat(body.get("eventKind").asString()).isEqualTo("VOTE_CLOSE");
        assertThat(jdbc.queryForObject("SELECT is_demo FROM rooms WHERE id = ?", Boolean.class, normal)).isTrue();
        assertThat(demoClockAt(normal)).isAfterOrEqualTo(closes);
    }

    @Test
    @DisplayName("기동 이니셜라이저는 일반 방을 모두 데모 방으로 바꾸고, 이미 데모인 방의 시각은 건드리지 않는다")
    void 이니셜라이저가_기존_방을_데모로_바꾼다() throws Exception {
        long normal = room();
        jdbc.update("UPDATE rooms SET is_demo = false, demo_clock_at = NULL WHERE id = ?", normal);

        initializer.run(null);

        assertThat(jdbc.queryForObject("SELECT is_demo FROM rooms WHERE id = ?", Boolean.class, normal)).isTrue();
        assertThat(demoClockAt(room)).isEqualTo(START);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM rooms WHERE NOT is_demo", Integer.class)).isZero();
    }

    // ---------------------------------------------------------------------------
    // 에이전트가 말할 상황 우선 규칙(SCHEDULED_CHECK는 폴백, 담당자 있는 할 일만 후보, 위험한 할 일은 TASK_RISKY)
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("담당자 있는 할 일의 마감 48시간 전이 다음 고충 처리 시각보다 늦어도 SCHEDULED_CHECK가 아니라 TASK_DUE_SOON으로 간다")
    void 담당자_있는_먼_마감은_정기_점검보다_우선한다() throws Exception {
        assignedTask(room, ownerMemberOf(room), Instant.parse("2026-12-20T00:00:00Z"));

        JsonNode body = ok(next(room, owner, "due-soon"));

        assertThat(body.get("eventKind").asString()).isEqualTo("TASK_DUE_SOON");
        assertThat(demoClockAt(room)).isEqualTo(Instant.parse("2026-12-18T00:00:00Z"));
    }

    @Test
    @DisplayName("담당자 없는 할 일만 있으면 에이전트가 물을 수 없어 후보가 아니고 SCHEDULED_CHECK로 간다")
    void 담당자_없는_할_일은_후보가_아니다() throws Exception {
        task(room, Instant.parse("2026-12-20T00:00:00Z"), null);

        assertThat(ok(next(room, owner, "unassigned")).get("eventKind").asString()).isEqualTo("SCHEDULED_CHECK");
        assertThat(demoClockAt(room)).isEqualTo(Instant.parse("2026-12-14T12:00:00Z"));
    }

    @Test
    @DisplayName("이미 위험한 담당 할 일이 있고 오늘 아직 안 물었으면 다음 정각(TASK_RISKY)으로 간다")
    void 위험하고_오늘_안_물었으면_다음_정각() throws Exception {
        assignedTask(room, ownerMemberOf(room), Instant.parse("2026-12-14T20:00:00Z"));

        JsonNode body = ok(next(room, owner, "risky-new"));

        assertThat(body.get("eventKind").asString()).isEqualTo("TASK_RISKY");
        assertThat(demoClockAt(room)).isEqualTo(Instant.parse("2026-12-14T02:00:00Z"));
    }

    @Test
    @DisplayName("이미 위험하고 오늘 이미 물었으면 방 현지 다음 날 00:00(서울 12-15 00:00 = 12-14T15:00Z)으로 간다")
    void 위험하고_오늘_물었으면_다음_날_자정() throws Exception {
        long member = ownerMemberOf(room);
        long taskId = assignedTask(room, member, Instant.parse("2026-12-14T20:00:00Z"));
        long question = jdbc.queryForObject("insert into messages (room_id, visibility, sender_kind, kind, body, "
                + "sequence, created_at, updated_at) values (?, 'TEAM', 'AGENT', 'FOLLOWUP', '진행 어때요?', "
                + "(select coalesce(max(sequence), 0) + 1 from messages where room_id = ?), now(), now()) returning id",
                Long.class, room, room);
        jdbc.update("insert into followups (room_id, member_id, local_date, task_id, question_message_id, "
                + "created_at, updated_at) values (?, ?, date '2026-12-14', ?, ?, now(), now())",
                room, member, taskId, question);

        JsonNode body = ok(next(room, owner, "risky-asked"));

        assertThat(body.get("eventKind").asString()).isEqualTo("TASK_RISKY");
        assertThat(demoClockAt(room)).isEqualTo(Instant.parse("2026-12-14T15:00:00Z"));
    }

    @Test
    @DisplayName("고충이 있는 방과 없는 방에 같은 할 일이 있어도 응답은 같다(폴백 규칙이 익명성을 해치지 않는다)")
    void 할_일이_있어도_고충_유무와_응답이_무관하다() throws Exception {
        long other = demoRoom();
        assignedTask(room, ownerMemberOf(room), Instant.parse("2026-12-20T00:00:00Z"));
        assignedTask(other, ownerMemberOf(other), Instant.parse("2026-12-20T00:00:00Z"));
        long member = ownerMemberOf(other);
        long messageId = jdbc.queryForObject("insert into messages (room_id, sequence, visibility, "
                + "private_member_id, sender_member_id, sender_kind, kind, body, created_at, updated_at) "
                + "values (?, 1, 'PRIVATE', ?, ?, 'MEMBER', 'CHAT', '시험용 원문', now(), now()) returning id",
                Long.class, other, member, member);
        jdbc.update("insert into complaints (room_id, reporter_member_id, source_message_id, status, created_at, "
                + "updated_at) values (?, ?, ?, 'RECEIVED', now(), now())", other, member, messageId);

        JsonNode without = ok(next(room, owner, "t-a"));
        JsonNode with = ok(next(other, owner, "t-b"));

        assertThat(with.get("eventKind")).isEqualTo(without.get("eventKind"));
        assertThat(with.get("roomNow")).isEqualTo(without.get("roomNow"));
        assertThat(with.get("triggerCount")).isEqualTo(without.get("triggerCount"));
    }

    // ---------------------------------------------------------------------------
    // 도우미
    // ---------------------------------------------------------------------------

    private ResultActions next(long roomId, long user, String key) throws Exception {
        return mvc.perform(post("/api/v1/rooms/{roomId}/demo/next", roomId)
                .header("Authorization", bearer(user)).header("Idempotency-Key", key));
    }

    private JsonNode ok(ResultActions result) throws Exception {
        return json.readTree(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private Instant demoClockAt(long roomId) {
        return jdbc.queryForObject("SELECT demo_clock_at FROM rooms WHERE id = ?", Timestamp.class, roomId).toInstant();
    }

    private long openVote(Instant closesAt) {
        return openVoteIn(room, closesAt);
    }

    // MEETING_TIME 투표는 회의가 있어야 한다(DB CHECK)
    private long openVoteIn(long roomId, Instant closesAt) {
        long meetingId = jdbc.queryForObject("insert into meetings (room_id, status, version, created_at, updated_at) "
                + "values (?, 'VOTING', 0, now(), now()) returning id", Long.class, roomId);
        return votes.open(new NewVote(roomId, VoteKind.MEETING_TIME, meetingId, null, null, "언제 만날까", closesAt,
                List.of(new NewVote.NewOption("A", "SELECT_SLOT", Map.of()),
                        new NewVote.NewOption("B", "SELECT_SLOT", Map.of())))).voteId();
    }

    // 진행률 0%(체크 안 한 단계 1개)인 할 일. 담당자 memberId가 null이면 담당자가 없다
    private long task(long roomId, Instant dueAt, Long memberId) {
        long taskId = jdbc.queryForObject("insert into tasks (room_id, title, required_skills, estimated_minutes, "
                + "due_at, status, source, is_active, version, created_at, updated_at) values (?, '할 일', "
                + "'[]'::jsonb, 60, ?, 'TODO', 'MANUAL', true, 1, now(), now()) returning id", Long.class,
                roomId, Timestamp.from(dueAt));
        jdbc.update("insert into task_steps (task_id, text, position, created_at, updated_at) "
                + "values (?, '초안', 0, now(), now())", taskId);
        if (memberId != null) {
            long assignmentId = jdbc.queryForObject("insert into task_assignments (task_id, member_id, status, "
                    + "reason, score_snapshot, volunteered, proposed_at, created_at, updated_at) values (?, ?, "
                    + "'ACCEPTED', '시험', '{\"score\":1.0,\"ruleVersion\":\"test\",\"skillMatch\":1,\"availableMinutes\":60,\"assignedMinutes\":0}'::jsonb, false, now(), now(), now()) returning id", Long.class,
                    taskId, memberId);
            jdbc.update("update tasks set current_assignment_id = ? where id = ?", assignmentId, taskId);
        }
        return taskId;
    }

    private long assignedTask(long roomId, long memberId, Instant dueAt) {
        return task(roomId, dueAt, memberId);
    }

    private long ownerMember() {
        return ownerMemberOf(room);
    }

    private long ownerMemberOf(long roomId) {
        return jdbc.queryForObject("SELECT id FROM room_members WHERE room_id = ? AND role = 'OWNER'", Long.class, roomId);
    }

    private String bearer(long user) {
        return "Bearer " + tokens.issue(user).accessToken();
    }

    private long room() {
        return Long.parseLong(creation.create(owner, UUID.randomUUID().toString(), new RoomInput("데모 방",
                OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장별명", true, true)).body().id());
    }

    private long demoRoom() {
        long id = room();
        jdbc.update("UPDATE rooms SET is_demo = true, demo_clock_at = ? WHERE id = ?", Timestamp.from(START), id);
        return id;
    }
}
