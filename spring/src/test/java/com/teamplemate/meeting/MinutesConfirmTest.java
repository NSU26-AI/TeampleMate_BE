/*
 * 회의록 확인·할 일 생성(A051)을 확인한다.
 * 막으려는 문제: 확인하지 않은 후보가 할 일이 되는 것, 같은 확정이 할 일·실행을 늘리는 것, 동시에 두 번 확정되어
 * 할 일이 두 벌 생기는 것, 오래된 화면(version)으로 확정되는 것, 방장이 아닌 사람의 확정, 다른 방의 업무에 연결하는 것,
 * 확정 뒤 회의록(ck_minutes_confirm)·결정·MINUTES_READY 실행이 서로 어긋나는 것.
 * 실행은 테스트 기본 설정으로 자동 시작이 꺼져 있어 QUEUED 행으로 남는다.
 */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.meeting.service.MeetingCreationService;
import com.teamplemate.meeting.service.MinutesConfirmedEvent;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.vote.VoteRows;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
@RecordApplicationEvents
class MinutesConfirmTest {

    private static final Instant STARTS = Instant.parse("2026-12-16T01:00:00Z");
    // 방 시간대(Asia/Seoul)로 2026-12-16 11:00
    private static final Instant ENDS = Instant.parse("2026-12-16T02:00:00Z");
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    private final JsonMapper json = new JsonMapper();

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private MeetingCreationService creation;
    @Autowired
    private FakeCurrentMemberPort currentMember;
    @Autowired
    private FakeRoomClockPort clock;
    @Autowired
    private ApplicationEvents events;
    @Autowired
    private com.teamplemate.meeting.service.AttendanceStatsService stats;

    private MockMvc mvc;
    private long roomId;
    private long owner;
    private long mate;
    private long meetingId;

    @BeforeEach
    void seed() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        VoteRows.clear(jdbc);
        currentMember.clear();
        clock.clear();
        roomId = VoteRows.room(jdbc);
        owner = VoteRows.owner(jdbc, roomId);
        mate = VoteRows.member(jdbc, roomId, "나영", "ACTIVE");
        meetingId = creation.createScheduled(roomId, STARTS, ENDS, List.of(owner, mate));
        clock.setRoomNow(roomId, STARTS);
        clock.setRoomZone(roomId, SEOUL);
        currentMember.signIn(roomId, owner, true);
        // c1: 마감·추정·단계 모두 있음, c2: 마감·추정·단계 없음(기본값), c3: 확인하지 않을 후보
        minutes("[" + candidate("c1", "자료 조사", "\"2026-12-20\"", "90", "[\"단계1\",\"단계2\"]") + ","
                + candidate("c2", "발표 준비", "null", "null", "[]") + ","
                + candidate("c3", "버릴 후보", "null", "60", "[\"x\"]") + "]");
        decision("발표는 금요일");
        decision("보류할 것");
    }

    @Test
    @DisplayName("확인한 후보만 할 일이 되고, 마감은 방 시간대 23:59:59, 비면 기본값이 들어간다")
    void createsOnlyAccepted() throws Exception {
        MockHttpServletResponse res = confirm(1, "[\"c1\",\"c2\"]", "[]", key());

        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(body(res).get("state")).isEqualTo("CONFIRMED");
        assertThat(count("tasks")).isEqualTo(2);
        Map<String, Object> c1 = jdbc.queryForMap("select * from tasks where origin_candidate_key = 'c1'");
        assertThat(c1.get("source")).isEqualTo("MEETING");
        assertThat(c1.get("meeting_id")).isEqualTo(meetingId);
        assertThat(c1.get("is_active")).isEqualTo(true);
        assertThat(c1.get("estimated_minutes")).isEqualTo(90);
        // 2026-12-20 23:59:59 KST = 14:59:59 UTC
        assertThat(((java.sql.Timestamp) c1.get("due_at")).toInstant())
                .isEqualTo(Instant.parse("2026-12-20T14:59:59Z"));
        assertThat(count("task_steps where task_id = " + c1.get("id"))).isEqualTo(2);

        Map<String, Object> c2 = jdbc.queryForMap("select * from tasks where origin_candidate_key = 'c2'");
        assertThat(c2.get("estimated_minutes")).isEqualTo(60);
        // 회의 종료 2026-12-16 11:00 KST + 7일 = 2026-12-23 11:00 KST
        assertThat(((java.sql.Timestamp) c2.get("due_at")).toInstant())
                .isEqualTo(Instant.parse("2026-12-23T02:00:00Z"));
        assertThat(jdbc.queryForList("select text from task_steps where task_id = ?", String.class, c2.get("id")))
                .containsExactly("발표 준비");
        assertThat(count("tasks where origin_candidate_key = 'c3'")).isZero();
    }

    @Test
    @DisplayName("회의록은 확정자와 시각이 기록되어 CONFIRMED가 되고, 결정은 확정되며, 회의는 COMPLETED 그대로")
    void marksConfirmed() throws Exception {
        jdbc.update("update meetings set status = 'COMPLETED' where id = ?", meetingId);

        confirm(1, "[\"c1\"]", "[]", key());

        Map<String, Object> row = jdbc.queryForMap("select * from meeting_minutes where meeting_id = ?", meetingId);
        assertThat(row.get("state")).isEqualTo("CONFIRMED");
        assertThat(row.get("confirmed_by_member_id")).isEqualTo(owner);
        assertThat(((java.sql.Timestamp) row.get("confirmed_at")).toInstant()).isEqualTo(STARTS);
        assertThat(count("decisions where meeting_id = " + meetingId + " and confirmed")).isEqualTo(2);
        assertThat(jdbc.queryForObject("select status from meetings where id = ?", String.class, meetingId))
                .isEqualTo("COMPLETED");
        assertThat(events.stream(MinutesConfirmedEvent.class).toList())
                .containsExactly(new MinutesConfirmedEvent(meetingId, roomId));
    }

    @Test
    @DisplayName("수동 입력 경로: 예정(SCHEDULED) 회의를 확정하면 COMPLETED가 되어 출석 통계(A097)의 meetingCount에 잡힌다")
    void confirmCompletesScheduledMeeting() throws Exception {
        assertThat(jdbc.queryForObject("select status from meetings where id = ?", String.class, meetingId))
                .isEqualTo("SCHEDULED");

        assertThat(confirm(1, "[\"c1\"]", "[]", key()).getStatus()).isEqualTo(200);

        assertThat(jdbc.queryForObject("select status from meetings where id = ?", String.class, meetingId))
                .isEqualTo("COMPLETED");
        assertThat(stats.stats(roomId, STARTS.minusSeconds(3600), ENDS.plusSeconds(3600)).meetingCount())
                .isEqualTo(1);
    }

    @Test
    @DisplayName("취소된 회의는 확정을 409 INVALID_STATE로 거절하고 할 일을 만들지 않는다")
    void cancelledMeetingCannotBeConfirmed() throws Exception {
        jdbc.update("update meetings set status = 'CANCELLED' where id = ?", meetingId);

        MockHttpServletResponse response = confirm(1, "[\"c1\"]", "[]", key());

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(body(response).get("code")).isEqualTo("INVALID_STATE");
        assertThat(count("tasks")).isZero();
        assertThat(jdbc.queryForObject("select state from meeting_minutes where meeting_id = ?", String.class,
                meetingId)).isEqualTo("DRAFT");
    }

    @Test
    @DisplayName("담당 제안이 없는 할 일이 있으면 MINUTES_READY 실행이 정확히 1건, 키는 {meetingId}:{version}")
    void createsMinutesReadyRun() throws Exception {
        confirm(1, "[\"c1\",\"c2\"]", "[]", key());

        assertThat(count("agent_runs")).isEqualTo(1);
        Map<String, Object> run = jdbc.queryForMap("select * from agent_runs");
        assertThat(run.get("trigger_kind")).isEqualTo("MINUTES_READY");
        assertThat(run.get("trigger_key")).isEqualTo(meetingId + ":1");
    }

    @Test
    @DisplayName("같은 키로 같은 확정을 다시 보내면 같은 응답이고 할 일·실행이 늘지 않는다")
    void sameKeyIsIdempotent() throws Exception {
        String key = key();
        MockHttpServletResponse first = confirm(1, "[\"c1\",\"c2\"]", "[]", key);
        MockHttpServletResponse second = confirm(1, "[\"c1\",\"c2\"]", "[]", key);

        assertThat(second.getStatus()).isEqualTo(200);
        assertThat(body(second)).isEqualTo(body(first));
        assertThat(count("tasks")).isEqualTo(2);
        assertThat(count("agent_runs")).isEqualTo(1);
    }

    @Test
    @DisplayName("같은 키에 다른 본문은 409 IDEMPOTENCY_KEY_REUSED")
    void sameKeyDifferentBody() throws Exception {
        String key = key();
        confirm(1, "[\"c1\"]", "[]", key);

        MockHttpServletResponse res = confirm(1, "[\"c2\"]", "[]", key);

        assertThat(res.getStatus()).isEqualTo(409);
        assertThat(body(res).get("code")).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    @DisplayName("이미 확정된 회의록은 다른 키로 다시 확정하면 409 INVALID_STATE이고 할 일은 늘지 않는다")
    void alreadyConfirmed() throws Exception {
        confirm(1, "[\"c1\"]", "[]", key());

        MockHttpServletResponse res = confirm(1, "[\"c1\"]", "[]", key());

        assertThat(res.getStatus()).isEqualTo(409);
        assertThat(body(res).get("code")).isEqualTo("INVALID_STATE");
        assertThat(count("tasks")).isEqualTo(1);
    }

    @Test
    @DisplayName("오래된 version은 409 VERSION_CONFLICT이고 아무것도 바뀌지 않는다")
    void staleVersion() throws Exception {
        MockHttpServletResponse res = confirm(7, "[\"c1\"]", "[]", key());

        assertThat(res.getStatus()).isEqualTo(409);
        assertThat(body(res).get("code")).isEqualTo("VERSION_CONFLICT");
        assertThat(count("tasks")).isZero();
        assertThat(jdbc.queryForObject("select state from meeting_minutes where meeting_id = ?", String.class,
                meetingId)).isEqualTo("DRAFT");
    }

    @Test
    @DisplayName("알 수 없는 후보 키, 중복 키, accepted와 links 양쪽에 있는 키는 400이고 아무것도 만들지 않는다")
    void invalidKeys() throws Exception {
        long existing = VoteRows.task(jdbc, roomId, "기존 업무");
        String link = "[{\"candidateKey\":\"c1\",\"taskId\":\"" + existing + "\"}]";

        assertThat(confirm(1, "[\"zzz\"]", "[]", key()).getStatus()).isEqualTo(400);
        assertThat(confirm(1, "[\"c1\",\"c1\"]", "[]", key()).getStatus()).isEqualTo(400);
        assertThat(confirm(1, "[\"c1\"]", link, key()).getStatus()).isEqualTo(400);
        assertThat(confirm(1, "[]", "[{\"candidateKey\":\"zzz\",\"taskId\":\"" + existing + "\"}]", key())
                .getStatus()).isEqualTo(400);
        assertThat(confirm(1, "[]", link.replace("]", "") + "," + link.substring(1), key()).getStatus())
                .isEqualTo(400);

        assertThat(count("tasks")).isEqualTo(1);
        assertThat(jdbc.queryForObject("select state from meeting_minutes where meeting_id = ?", String.class,
                meetingId)).isEqualTo("DRAFT");
    }

    @Test
    @DisplayName("기존 업무에 연결한 후보는 새로 만들지 않고, 다른 방의 업무 ID는 404")
    void links() throws Exception {
        long existing = VoteRows.task(jdbc, roomId, "기존 업무");
        long otherRoom = VoteRows.room(jdbc);
        long foreign = VoteRows.task(jdbc, otherRoom, "남의 업무");

        MockHttpServletResponse hidden = confirm(1, "[]",
                "[{\"candidateKey\":\"c1\",\"taskId\":\"" + foreign + "\"}]", key());
        assertThat(hidden.getStatus()).isEqualTo(404);
        assertThat(jdbc.queryForObject("select state from meeting_minutes where meeting_id = ?", String.class,
                meetingId)).isEqualTo("DRAFT");

        MockHttpServletResponse ok = confirm(1, "[\"c2\"]",
                "[{\"candidateKey\":\"c1\",\"taskId\":\"" + existing + "\"}]", key());
        assertThat(ok.getStatus()).isEqualTo(200);
        assertThat(count("tasks where origin_candidate_key = 'c1'")).isZero();
        assertThat(count("tasks where origin_candidate_key = 'c2'")).isEqualTo(1);
    }

    @Test
    @DisplayName("방장이 아니면 403이고, 회의록이 없거나 다른 방 회의면 404")
    void permissionsAndHidden() throws Exception {
        currentMember.signIn(roomId, mate, false);
        assertThat(confirm(1, "[\"c1\"]", "[]", key()).getStatus()).isEqualTo(403);
        assertThat(count("tasks")).isZero();

        currentMember.signIn(roomId, owner, true);
        long otherRoom = VoteRows.room(jdbc);
        long foreign = creation.createScheduled(otherRoom, STARTS, ENDS, List.of(VoteRows.owner(jdbc, otherRoom)));
        assertThat(confirm(foreign, 1, "[\"c1\"]", "[]", key()).getStatus()).isEqualTo(404);
        long noMinutes = creation.createScheduled(roomId, STARTS, ENDS, List.of(owner));
        assertThat(confirm(noMinutes, 1, "[]", "[]", key()).getStatus()).isEqualTo(404);
    }

    @Test
    @DisplayName("키 없이 보내면 400")
    void keyRequired() throws Exception {
        MockHttpServletResponse res = mvc.perform(put(url(meetingId))
                .contentType(MediaType.APPLICATION_JSON)
                .content(request(1, "[\"c1\"]", "[]"))).andReturn().getResponse();

        assertThat(res.getStatus()).isEqualTo(400);
    }

    @Test
    @DisplayName("같은 확정을 서로 다른 키로 동시에 보내도 할 일은 한 벌이고 성공은 하나뿐")
    void concurrentConfirm() throws Exception {
        int n = 4;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch ready = new CountDownLatch(n);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String key = key();
            results.add(pool.submit(() -> {
                currentMember.signInOnThisThread(roomId, owner, true);
                try {
                    ready.countDown();
                    go.await();
                    return confirm(1, "[\"c1\",\"c2\"]", "[]", key).getStatus();
                } finally {
                    currentMember.clearThread();
                }
            }));
        }
        ready.await();
        go.countDown();
        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> f : results) {
            statuses.add(f.get());
        }
        pool.shutdown();

        assertThat(statuses.stream().filter(s -> s == 200).count()).isEqualTo(1);
        assertThat(statuses.stream().filter(s -> s != 200)).allMatch(s -> s == 409);
        assertThat(count("tasks")).isEqualTo(2);
        assertThat(count("agent_runs")).isEqualTo(1);
    }

    // ---------- 도우미 ----------

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private String url(long meeting) {
        return "/api/v1/rooms/" + roomId + "/meetings/" + meeting + "/minutes/confirmation";
    }

    private static String request(int version, String accepted, String links) {
        return "{\"version\":" + version + ",\"acceptedCandidateKeys\":" + accepted + ",\"existingTaskLinks\":"
                + links + "}";
    }

    private MockHttpServletResponse confirm(int version, String accepted, String links, String key)
            throws Exception {
        return confirm(meetingId, version, accepted, links, key);
    }

    private MockHttpServletResponse confirm(long meeting, int version, String accepted, String links, String key)
            throws Exception {
        return mvc.perform(put(url(meeting)).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(request(version, accepted, links)))
                .andReturn().getResponse();
    }

    private static String candidate(String key, String title, String dueAt, String minutes, String steps) {
        return "{\"candidateKey\":\"" + key + "\",\"existingTaskId\":null,\"title\":\"" + title
                + "\",\"description\":\"\",\"volunteerMemberId\":null,\"dueAt\":" + dueAt
                + ",\"requiredSkills\":[],\"estimatedMinutes\":" + minutes + ",\"stepTexts\":" + steps
                + ",\"rubricItemIds\":[]}";
    }

    private void minutes(String candidatesJson) {
        jdbc.update("insert into meeting_minutes (meeting_id, summary, task_candidates, state, version, "
                + "created_at, updated_at) values (?, '요약', ?::jsonb, 'DRAFT', 1, now(), now())", meetingId,
                candidatesJson);
    }

    private void decision(String text) {
        jdbc.update("insert into decisions (meeting_id, text, status, source_utterance_ids, confirmed, created_at, "
                + "updated_at) values (?, ?, 'DECIDED', '[]'::jsonb, false, now(), now())", meetingId, text);
    }

    // 조건절까지 받아 count한다. 예: count("tasks where is_active")
    private int count(String fromAndWhere) {
        return jdbc.queryForObject("select count(*) from " + fromAndWhere, Integer.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> body(MockHttpServletResponse response) throws Exception {
        return json.readValue(response.getContentAsString(StandardCharsets.UTF_8), Map.class);
    }
}
