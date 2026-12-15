/*
 * 회의 시간 투표 생성(A041) → 결과 반영 → 확정(A042) → 캘린더(A043)를 한 흐름으로 확인한다.
 * 후보(A 소유, #116)는 FakeMeetingCandidatePort로 넣는다.
 */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.meeting.port.FakeBlockedTaskPort;
import com.teamplemate.meeting.port.FakeMeetingCandidatePort;
import com.teamplemate.meeting.port.MeetingCandidatePort.Candidate;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.vote.VoteRows;
import com.teamplemate.vote.service.BallotService;
import com.teamplemate.vote.service.VoteCloser;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = "teamplemate.vote.close-cron=-")
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class MeetingTimeVoteApiTest {

    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");
    private static final Instant CLOSES = Instant.parse("2026-12-15T12:00:00Z");
    private static final Instant SLOT1_START = Instant.parse("2026-12-16T01:00:00Z");
    private static final Instant SLOT1_END = Instant.parse("2026-12-16T02:00:00Z");
    private static final Instant SLOT2_START = Instant.parse("2026-12-17T05:00:00Z");
    private static final Instant SLOT2_END = Instant.parse("2026-12-17T06:30:00Z");

    private final JsonMapper json = new JsonMapper();

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private FakeCurrentMemberPort currentMember;
    @Autowired
    private FakeRoomClockPort clock;
    @Autowired
    private FakeMeetingCandidatePort candidates;
    @Autowired
    private FakeBlockedTaskPort blockedTasks;
    @Autowired
    private BallotService ballots;
    @Autowired
    private VoteCloser closer;

    private MockMvc mvc;
    private long roomId;
    private long owner;
    private long mate;
    private long meetingId;

    @BeforeEach
    void seed() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        VoteRows.clear(jdbc);
        jdbc.execute("truncate table idempotency_records, decisions, meeting_agenda_items, meetings restart identity cascade");
        currentMember.clear();
        clock.clear();
        candidates.clear();
        blockedTasks.clear();
        roomId = VoteRows.room(jdbc);
        owner = VoteRows.owner(jdbc, roomId);
        mate = VoteRows.member(jdbc, roomId, "나영", "ACTIVE");
        meetingId = meeting(roomId, "DRAFT");
        clock.setRoomNow(roomId, NOW);
        clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
        currentMember.signIn(roomId, mate, false);
        candidates.add(roomId, meetingId, candidate(11, SLOT1_START, SLOT1_END, Instant.parse("2026-12-16T00:00:00Z")));
        candidates.add(roomId, meetingId, candidate(12, SLOT2_START, SLOT2_END, Instant.parse("2026-12-16T00:00:00Z")));
        candidates.add(roomId, meetingId, candidate(13, SLOT2_START, SLOT2_END, Instant.parse("2026-12-14T00:00:00Z")));
    }

    @Test
    @DisplayName("투표 생성 → 마감·결과 반영 → 확정 → .ics까지 한 흐름으로 이어진다")
    @SuppressWarnings("unchecked")
    void fullFlow() throws Exception {
        blockedTasks.set(roomId, List.of("발표 자료"));
        long otherMeeting = meeting(roomId, "COMPLETED");
        decision(otherMeeting, "DEFERRED", true, "예산 확정은 다음 회의로");
        decision(otherMeeting, "DEFERRED", false, "확정 전 초안 보류");
        decision(otherMeeting, "DECIDED", true, "이미 정한 결정");
        long foreignRoom = VoteRows.room(jdbc);
        decision(meeting(foreignRoom, "COMPLETED"), "DEFERRED", true, "다른 방 보류");

        MockHttpServletResponse created = createVote(roomId, meetingId, "k-1", "[\"11\",\"12\"]", CLOSES);
        assertThat(created.getStatus()).isEqualTo(201);
        Map<String, Object> vote = body(created);
        assertThat(vote.get("kind")).isEqualTo("MEETING_TIME");
        assertThat(vote.get("status")).isEqualTo("OPEN");
        List<Map<String, Object>> options = (List<Map<String, Object>>) vote.get("options");
        assertThat(options).extracting(o -> o.get("label")).containsExactly("12/16(수) 10:00–11:00",
                "12/17(목) 14:00–15:30");
        assertThat(options).extracting(o -> o.get("action")).containsOnly("SELECT_SLOT");
        assertThat(status()).isEqualTo("VOTING");

        // 두 번째 후보에 몰아 주고 마감시킨다
        long voteId = Long.parseLong((String) vote.get("id"));
        long secondOption = Long.parseLong((String) options.get(1).get("id"));
        ballots.cast(roomId, voteId, mate, secondOption);
        ballots.cast(roomId, voteId, owner, secondOption);
        clock.setRoomNow(roomId, CLOSES);
        closer.process(roomId);
        assertThat(jdbc.queryForObject("select status from votes where id = ?", String.class, voteId))
                .isEqualTo("APPLIED");
        Map<String, Object> adopted = jdbc.queryForMap("select status, starts_at, ends_at from meetings where id = ?",
                meetingId);
        assertThat(adopted.get("status")).isEqualTo("VOTING");
        assertThat(((java.sql.Timestamp) adopted.get("starts_at")).toInstant()).isEqualTo(SLOT2_START);

        // 확정 전에는 .ics가 없다
        assertThat(calendar(roomId, meetingId).getStatus()).isEqualTo(409);

        // version: 투표 열기(1→2), 채택 시각 기록(2→3)
        currentMember.signIn(roomId, owner, true);
        MockHttpServletResponse confirmed = confirm(roomId, meetingId, "k-2", 3, "강의실 3, 3층", "[\"발표 순서\"]");
        assertThat(confirmed.getStatus()).isEqualTo(200);
        Map<String, Object> meeting = body(confirmed);
        assertThat(meeting.get("status")).isEqualTo("SCHEDULED");
        assertThat(meeting.get("startsAt")).isEqualTo("2026-12-17T05:00:00Z");
        assertThat(meeting.get("endsAt")).isEqualTo("2026-12-17T06:30:00Z");
        assertThat(meeting.get("location")).isEqualTo("강의실 3, 3층");
        assertThat(meeting.get("version")).isEqualTo(4);
        List<Map<String, Object>> agenda = (List<Map<String, Object>>) meeting.get("agendaItems");
        assertThat(agenda).extracting(a -> a.get("sourceKind")).containsExactly("MANUAL", "DEFERRED_DECISION",
                "BLOCKED_TASK");
        assertThat(agenda).extracting(a -> a.get("text")).containsExactly("발표 순서", "예산 확정은 다음 회의로",
                "막힌 업무: 발표 자료");

        currentMember.signIn(roomId, mate, false);
        MockHttpServletResponse ics = calendar(roomId, meetingId);
        assertThat(ics.getStatus()).isEqualTo(200);
        assertThat(ics.getContentType()).startsWith("text/calendar");
        String text = ics.getContentAsString(StandardCharsets.UTF_8);
        assertThat(text).contains("DTSTART:20261217T050000Z\r\n").contains("DTEND:20261217T063000Z\r\n")
                .contains("LOCATION:강의실 3\\, 3층\r\n").contains("예산 확정은 다음 회의로");
    }

    @Test
    @DisplayName("만료된 후보로는 투표를 만들 수 없고 회의는 DRAFT 그대로다")
    void expiredCandidateIsRejected() throws Exception {
        MockHttpServletResponse response = createVote(roomId, meetingId, "k-1", "[\"11\",\"13\"]", CLOSES);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(status()).isEqualTo("DRAFT");
        assertThat(jdbc.queryForObject("select count(*) from votes", Integer.class)).isZero();
    }

    @Test
    @DisplayName("다른 방·다른 회의의 후보나 없는 후보는 404")
    void foreignCandidateIsHidden() throws Exception {
        long otherMeeting = meeting(roomId, "DRAFT");
        candidates.add(roomId, otherMeeting, candidate(21, SLOT1_START, SLOT1_END, Instant.parse("2026-12-16T00:00:00Z")));

        assertThat(createVote(roomId, meetingId, "k-1", "[\"21\"]", CLOSES).getStatus()).isEqualTo(404);
        assertThat(createVote(roomId, meetingId, "k-2", "[\"999\"]", CLOSES).getStatus()).isEqualTo(404);
    }

    @Test
    @DisplayName("다른 방의 회의는 404, 방 구성원이 아니면 403")
    void roomBoundaries() throws Exception {
        long foreign = meeting(VoteRows.room(jdbc), "DRAFT");

        assertThat(createVote(roomId, foreign, "k-1", "[\"11\"]", CLOSES).getStatus()).isEqualTo(404);
        assertThat(calendar(roomId, foreign).getStatus()).isEqualTo(404);
        currentMember.clear();
        assertThat(createVote(roomId, meetingId, "k-2", "[\"11\"]", CLOSES).getStatus()).isEqualTo(403);
    }

    @Test
    @DisplayName("이미 투표 중인 회의에 다시 열면 409이고 투표는 하나뿐이다")
    void secondVoteIsRejected() throws Exception {
        assertThat(createVote(roomId, meetingId, "k-1", "[\"11\"]", CLOSES).getStatus()).isEqualTo(201);

        assertThat(createVote(roomId, meetingId, "k-2", "[\"12\"]", CLOSES).getStatus()).isEqualTo(409);
        assertThat(jdbc.queryForObject("select count(*) from votes", Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("같은 멱등 키로 다시 보내면 같은 투표를 돌려주고, 다른 본문이면 409")
    void idempotentCreate() throws Exception {
        Map<String, Object> first = body(createVote(roomId, meetingId, "k-1", "[\"11\"]", CLOSES));
        Map<String, Object> again = body(createVote(roomId, meetingId, "k-1", "[\"11\"]", CLOSES));

        assertThat(again.get("id")).isEqualTo(first.get("id"));
        assertThat(body(createVote(roomId, meetingId, "k-1", "[\"12\"]", CLOSES)).get("code"))
                .isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    @DisplayName("후보 0개·4개·중복·잘못된 ID, 지난 마감 시각은 400")
    void invalidInputs() throws Exception {
        assertThat(createVote(roomId, meetingId, "k-1", "[]", CLOSES).getStatus()).isEqualTo(400);
        assertThat(createVote(roomId, meetingId, "k-2", "[\"11\",\"12\",\"13\",\"14\"]", CLOSES).getStatus())
                .isEqualTo(400);
        assertThat(createVote(roomId, meetingId, "k-3", "[\"11\",\"11\"]", CLOSES).getStatus()).isEqualTo(400);
        assertThat(createVote(roomId, meetingId, "k-4", "[\"abc\"]", CLOSES).getStatus()).isEqualTo(400);
        assertThat(createVote(roomId, meetingId, "k-5", "[\"11\"]", NOW).getStatus()).isEqualTo(400);
        assertThat(status()).isEqualTo("DRAFT");
    }

    @Test
    @DisplayName("후보 연동 전(운영 임시 어댑터)에는 503으로 알린다")
    void unavailableAdapterIs503() {
        var unavailable = new com.teamplemate.meeting.port.UnavailableMeetingCandidateAdapter();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> unavailable.find(roomId, meetingId, List.of(1L)))
                .isInstanceOfSatisfying(com.teamplemate.shared.error.ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(com.teamplemate.shared.error.ErrorCode.DEPENDENCY_UNAVAILABLE));
    }

    @Test
    @DisplayName("확정은 방장만 하고, version이 다르면 409, 채택된 시간이 없으면 409이다")
    void confirmGuards() throws Exception {
        createVote(roomId, meetingId, "k-1", "[\"11\"]", CLOSES);

        assertThat(confirm(roomId, meetingId, "c-1", 2, null, null).getStatus()).isEqualTo(403);
        currentMember.signIn(roomId, owner, true);
        // 투표 중이라 version은 2(DRAFT→VOTING), 아직 채택된 시간이 없다
        assertThat(confirm(roomId, meetingId, "c-2", 1, null, null).getStatus()).isEqualTo(409);
        assertThat(body(confirm(roomId, meetingId, "c-3", 1, null, null)).get("code")).isEqualTo("VERSION_CONFLICT");
        assertThat(body(confirm(roomId, meetingId, "c-4", 2, null, null)).get("code")).isEqualTo("INVALID_STATE");
        assertThat(status()).isEqualTo("VOTING");
    }

    @Test
    @DisplayName("투표 중이 아닌 회의에서 결과가 도착하면 투표는 CANCELLED이고 시각은 기록되지 않는다")
    void resultOnNonVotingMeetingCancels() throws Exception {
        Map<String, Object> vote = body(createVote(roomId, meetingId, "k-1", "[\"11\"]", CLOSES));
        jdbc.update("update meetings set status = 'CANCELLED' where id = ?", meetingId);
        long voteId = Long.parseLong((String) vote.get("id"));
        @SuppressWarnings("unchecked")
        long option = Long.parseLong((String) ((List<Map<String, Object>>) vote.get("options")).getFirst().get("id"));
        ballots.cast(roomId, voteId, mate, option);
        clock.setRoomNow(roomId, CLOSES);

        closer.process(roomId);

        assertThat(jdbc.queryForObject("select status from votes where id = ?", String.class, voteId))
                .isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("select starts_at from meetings where id = ?", Object.class, meetingId)).isNull();
    }

    @Test
    @DisplayName("취소된 회의의 .ics는 409")
    void cancelledMeetingHasNoCalendar() throws Exception {
        jdbc.update("update meetings set status = 'CANCELLED' where id = ?", meetingId);

        assertThat(calendar(roomId, meetingId).getStatus()).isEqualTo(409);
    }

    @Test
    @DisplayName("투표가 CANCELLED 된 뒤에는 VOTING 회의에서 다시 투표를 열 수 있다")
    void reopenAfterCancelledVote() throws Exception {
        long first = voteId(createVote(roomId, meetingId, "k-1", "[\"11\"]", CLOSES));
        jdbc.update("update votes set status = 'CANCELLED' where id = ?", first);
        int versionBefore = meetingVersion();

        MockHttpServletResponse again = createVote(roomId, meetingId, "k-2", "[\"12\"]", CLOSES);

        assertThat(again.getStatus()).isEqualTo(201);
        assertThat(status()).isEqualTo("VOTING");
        assertThat(meetingVersion()).isGreaterThan(versionBefore);
        assertThat(jdbc.queryForObject("select count(*) from votes", Integer.class)).isEqualTo(2);
    }

    @Test
    @DisplayName("결과가 적용된(APPLIED) 뒤 확정 전에는 다시 투표를 열 수 있고 이전 채택 시각이 지워진다")
    void reopenAfterAppliedClearsAdoptedSlot() throws Exception {
        long first = voteId(createVote(roomId, meetingId, "k-1", "[\"11\"]", CLOSES));
        long option = jdbc.queryForObject("select id from vote_options where vote_id = ?", Long.class, first);
        ballots.cast(roomId, first, mate, option);
        clock.setRoomNow(roomId, CLOSES);
        closer.process(roomId);
        assertThat(jdbc.queryForObject("select starts_at from meetings where id = ?", Object.class, meetingId))
                .isNotNull();

        MockHttpServletResponse again = createVote(roomId, meetingId, "k-2", "[\"12\"]",
                Instant.parse("2026-12-15T13:00:00Z"));

        assertThat(again.getStatus()).isEqualTo(201);
        assertThat(jdbc.queryForObject("select starts_at from meetings where id = ?", Object.class, meetingId))
                .isNull();
        assertThat(jdbc.queryForObject("select ends_at from meetings where id = ?", Object.class, meetingId))
                .isNull();
        // 시각이 없으면 다시 확정할 수 없다
        currentMember.signIn(roomId, owner, true);
        assertThat(body(confirm(roomId, meetingId, "c-1", meetingVersion(), null, null)).get("code"))
                .isEqualTo("INVALID_STATE");
    }

    @Test
    @DisplayName("열린 투표(OPEN, CLOSED)가 있으면 VOTING 회의도 409이고, 확정된 회의는 재투표 409")
    void reopenIsRejectedWhileOpenOrScheduled() throws Exception {
        long first = voteId(createVote(roomId, meetingId, "k-1", "[\"11\"]", CLOSES));
        assertThat(createVote(roomId, meetingId, "k-2", "[\"12\"]", CLOSES).getStatus()).isEqualTo(409);
        jdbc.update("update votes set status = 'CLOSED' where id = ?", first);
        assertThat(createVote(roomId, meetingId, "k-3", "[\"12\"]", CLOSES).getStatus()).isEqualTo(409);

        jdbc.update("update votes set status = 'APPLIED' where id = ?", first);
        jdbc.update("update meetings set status = 'SCHEDULED', starts_at = ?, ends_at = ? where id = ?",
                java.sql.Timestamp.from(SLOT1_START), java.sql.Timestamp.from(SLOT1_END), meetingId);
        assertThat(createVote(roomId, meetingId, "k-4", "[\"12\"]", CLOSES).getStatus()).isEqualTo(409);
    }

    @Test
    @DisplayName("마감 시각이 후보 만료 시각보다 늦으면 400이고, 같으면 통과한다")
    void closesAtMustNotExceedCandidateExpiry() throws Exception {
        Instant expiry = Instant.parse("2026-12-16T00:00:00Z");

        assertThat(createVote(roomId, meetingId, "k-1", "[\"11\"]", expiry.plusSeconds(1)).getStatus())
                .isEqualTo(400);
        assertThat(status()).isEqualTo("DRAFT");
        assertThat(createVote(roomId, meetingId, "k-2", "[\"11\"]", expiry).getStatus()).isEqualTo(201);
    }

    @Test
    @DisplayName("확정을 같은 멱등 키로 다시 보내면 같은 응답이고, 같은 키에 다른 본문이면 409 IDEMPOTENCY_KEY_REUSED")
    void confirmIsIdempotent() throws Exception {
        adoptSlot();
        currentMember.signIn(roomId, owner, true);
        int version = meetingVersion();

        Map<String, Object> first = body(confirm(roomId, meetingId, "c-1", version, "강의실", "[\"안건\"]"));
        MockHttpServletResponse replay = confirm(roomId, meetingId, "c-1", version, "강의실", "[\"안건\"]");
        MockHttpServletResponse other = confirm(roomId, meetingId, "c-1", version, "다른 곳", "[\"안건\"]");

        assertThat(replay.getStatus()).isEqualTo(200);
        assertThat(body(replay)).isEqualTo(first);
        assertThat(jdbc.queryForObject("select count(*) from meeting_agenda_items where meeting_id = ?",
                Integer.class, meetingId)).isEqualTo(1);
        assertThat(other.getStatus()).isEqualTo(409);
        assertThat(body(other).get("code")).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    @DisplayName("알 수 없는 필드가 있는 요청은 400이다")
    void unknownFieldsAreRejected() throws Exception {
        MockHttpServletResponse vote = mvc.perform(post("/api/v1/rooms/" + roomId + "/meetings/" + meetingId + "/time-votes")
                .header("Idempotency-Key", "u-1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"candidateIds\":[\"11\"],\"closesAt\":\"" + CLOSES + "\",\"x\":1}")).andReturn().getResponse();
        currentMember.signIn(roomId, owner, true);
        MockHttpServletResponse confirmation = mvc.perform(put("/api/v1/rooms/" + roomId + "/meetings/" + meetingId + "/confirmation")
                .header("Idempotency-Key", "u-2").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":1,\"x\":1}")).andReturn().getResponse();

        assertThat(vote.getStatus()).isEqualTo(400);
        assertThat(confirmation.getStatus()).isEqualTo(400);
        assertThat(status()).isEqualTo("DRAFT");
    }

    // 후보 11 하나로 투표를 열어 마감·적용까지 끝내 채택 시각을 기록한다
    private void adoptSlot() throws Exception {
        long id = voteId(createVote(roomId, meetingId, "adopt", "[\"11\"]", CLOSES));
        long option = jdbc.queryForObject("select id from vote_options where vote_id = ?", Long.class, id);
        ballots.cast(roomId, id, mate, option);
        clock.setRoomNow(roomId, CLOSES);
        closer.process(roomId);
    }

    private long voteId(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).isEqualTo(201);
        return Long.parseLong((String) body(response).get("id"));
    }

    private int meetingVersion() {
        return jdbc.queryForObject("select version from meetings where id = ?", Integer.class, meetingId);
    }

    private long meeting(long room, String status) {
        return jdbc.queryForObject("insert into meetings (room_id, status, version, created_at, updated_at) "
                + "values (?, ?, 1, now(), now()) returning id", Long.class, room, status);
    }

    private void decision(long meeting, String status, boolean confirmed, String text) {
        jdbc.update("insert into decisions (meeting_id, text, status, source_utterance_ids, confirmed, created_at, "
                + "updated_at) values (?, ?, ?, '[]'::jsonb, ?, now(), now())", meeting, text, status, confirmed);
    }

    private String status() {
        return jdbc.queryForObject("select status from meetings where id = ?", String.class, meetingId);
    }

    private static Candidate candidate(long id, Instant starts, Instant ends, Instant expires) {
        return new Candidate(id, starts, ends, "NONE", null, expires);
    }

    private MockHttpServletResponse createVote(long room, long meeting, String key, String ids, Instant closesAt)
            throws Exception {
        return mvc.perform(post("/api/v1/rooms/" + room + "/meetings/" + meeting + "/time-votes")
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content("{\"candidateIds\":" + ids + ",\"closesAt\":\"" + closesAt + "\"}")).andReturn().getResponse();
    }

    private MockHttpServletResponse confirm(long room, long meeting, String key, int version, String location,
            String agendaItems) throws Exception {
        String content = "{\"version\":" + version + (location == null ? "" : ",\"location\":\"" + location + "\"")
                + (agendaItems == null ? "" : ",\"agendaItems\":" + agendaItems) + "}";
        return mvc.perform(put("/api/v1/rooms/" + room + "/meetings/" + meeting + "/confirmation")
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(content))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse calendar(long room, long meeting) throws Exception {
        return mvc.perform(get("/api/v1/rooms/" + room + "/meetings/" + meeting + "/calendar")).andReturn()
                .getResponse();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> body(MockHttpServletResponse response) throws Exception {
        return json.readValue(response.getContentAsString(StandardCharsets.UTF_8), Map.class);
    }
}
