/*
 * 회의록 조회·수정(A049, A050), 전사 기록(A052), 화자 매핑(A053) API를 확인한다.
 * 막으려는 문제: 다른 방 회의 노출, OWNER 아닌 사람의 수정, 같은 version 동시 수정의 분실 갱신,
 * 확정 뒤 수정, 다른 회의 발언을 근거로 단 결정, 다른 방 팀원을 화자에 연결하는 것.
 */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.meeting.service.MeetingCreationService;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.vote.VoteRows;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class MinutesApiTest {

    private static final Instant STARTS = Instant.parse("2026-12-16T01:00:00Z");
    private static final Instant ENDS = Instant.parse("2026-12-16T02:00:00Z");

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
        currentMember.signIn(roomId, owner, true);
    }

    // ---------- A049 ----------

    @Test
    @DisplayName("A049: 회의록, 결정, 화자, 업무 후보를 계약대로 돌려준다")
    @SuppressWarnings("unchecked")
    void getMinutes() throws Exception {
        long speaker = speaker(meetingId, "SPEAKER_00");
        long u1 = utterance(meetingId, speaker, 1);
        long decision = decision(meetingId, "발표는 금요일", "DECIDED", "[" + u1 + "]");
        minutes(meetingId, "요약", "DRAFT");
        currentMember.signIn(roomId, mate, false);

        MockHttpServletResponse res = get(roomId, meetingId, "/minutes");

        assertThat(res.getStatus()).isEqualTo(200);
        Map<String, Object> body = body(res);
        assertThat(body).containsOnlyKeys("id", "version", "state", "summary", "decisions", "speakers",
                "taskCandidates");
        assertThat(body.get("version")).isEqualTo(1);
        assertThat(body.get("state")).isEqualTo("DRAFT");
        assertThat(body.get("summary")).isEqualTo("요약");
        Map<String, Object> d = ((List<Map<String, Object>>) body.get("decisions")).get(0);
        assertThat(d).containsOnlyKeys("id", "text", "status", "sourceUtteranceIds", "conflictsWithId");
        assertThat(d.get("id")).isEqualTo(String.valueOf(decision));
        assertThat(d.get("sourceUtteranceIds")).isEqualTo(List.of(String.valueOf(u1)));
        assertThat(d.get("conflictsWithId")).isNull();
        Map<String, Object> s = ((List<Map<String, Object>>) body.get("speakers")).get(0);
        assertThat(s).containsOnlyKeys("id", "speakerKey", "memberId", "mappingSource");
        assertThat(s.get("mappingSource")).isEqualTo("UNMAPPED");
        Map<String, Object> c = ((List<Map<String, Object>>) body.get("taskCandidates")).get(0);
        assertThat(c).containsOnlyKeys("candidateKey", "existingTaskId", "title", "description",
                "volunteerMemberId", "dueAt", "requiredSkills", "estimatedMinutes", "stepTexts", "rubricItemIds");
        assertThat(c.get("title")).isEqualTo("자료 조사");
        assertThat(c.get("dueAt")).isNull();
        assertThat(c.get("estimatedMinutes")).isEqualTo(90);
        assertThat(c.get("requiredSkills")).isEqualTo(List.of("검색"));
    }

    @Test
    @DisplayName("A049: 회의록이 없으면 404, 다른 방 회의도 404, 비구성원은 403")
    void getMinutesHidden() throws Exception {
        assertThat(get(roomId, meetingId, "/minutes").getStatus()).isEqualTo(404);

        minutes(meetingId, "요약", "DRAFT");
        long otherRoom = VoteRows.room(jdbc);
        long foreign = creation.createScheduled(otherRoom, STARTS, ENDS, List.of(VoteRows.owner(jdbc, otherRoom)));
        minutes(foreign, "다른 방", "DRAFT");
        assertThat(get(roomId, foreign, "/minutes").getStatus()).isEqualTo(404);

        currentMember.clear();
        assertThat(get(roomId, meetingId, "/minutes").getStatus()).isEqualTo(403);
    }

    // ---------- A050 ----------

    @Test
    @DisplayName("A050: 녹음 정리가 도는 중(PROCESSING)에 회의록이 없으면 첫 수동 저장을 409 INVALID_STATE로 거절한다")
    void firstSaveRejectedWhileProcessing() throws Exception {
        jdbc.update("update meetings set status = 'PROCESSING' where id = ?", meetingId);

        MockHttpServletResponse response = putMinutes(1, "수동 요약", "[]");

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(body(response).get("code")).isEqualTo("INVALID_STATE");
        assertThat(jdbc.queryForObject("select count(*) from meeting_minutes where meeting_id = ?", Integer.class,
                meetingId)).isZero();
    }

    @Test
    @DisplayName("A050: 회의록이 없을 때 처음 저장하면 DRAFT v1이 만들어지고, 두 번째 저장은 version 2")
    void firstSaveCreatesDraft() throws Exception {
        MockHttpServletResponse first = putMinutes(1, "수동 요약", "[]");
        assertThat(first.getStatus()).isEqualTo(200);
        Map<String, Object> body = body(first);
        assertThat(body.get("version")).isEqualTo(1);
        assertThat(body.get("state")).isEqualTo("DRAFT");
        assertThat(body.get("taskCandidates")).isEqualTo(List.of());

        MockHttpServletResponse second = putMinutes(1, "고친 요약", "[]");
        assertThat(second.getStatus()).isEqualTo(200);
        assertThat(body(second).get("version")).isEqualTo(2);
        assertThat(jdbc.queryForObject("select summary from meeting_minutes where meeting_id = ?", String.class,
                meetingId)).isEqualTo("고친 요약");
    }

    @Test
    @DisplayName("A050: 오래된 version은 409 VERSION_CONFLICT이고 내용은 그대로")
    void staleVersion() throws Exception {
        minutes(meetingId, "원본", "DRAFT");
        assertThat(putMinutes(1, "A", "[]").getStatus()).isEqualTo(200);

        MockHttpServletResponse stale = putMinutes(1, "B", "[]");

        assertThat(stale.getStatus()).isEqualTo(409);
        assertThat(body(stale).get("code")).isEqualTo("VERSION_CONFLICT");
        assertThat(jdbc.queryForObject("select summary from meeting_minutes where meeting_id = ?", String.class,
                meetingId)).isEqualTo("A");
    }

    @Test
    @DisplayName("A050: 같은 version으로 동시에 보내면 정확히 하나만 200")
    void concurrentOnlyOneWins() throws Exception {
        minutes(meetingId, "원본", "DRAFT");
        int n = 4;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch ready = new CountDownLatch(n);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String summary = "요약" + i;
            results.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                return putMinutes(1, summary, "[]").getStatus();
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
        assertThat(statuses.stream().filter(s -> s == 409).count()).isEqualTo(n - 1);
    }

    @Test
    @DisplayName("A050: OWNER가 아니면 403, 확정된 회의록은 INVALID_STATE")
    void ownerOnlyAndConfirmedBlocked() throws Exception {
        minutes(meetingId, "원본", "DRAFT");
        currentMember.signIn(roomId, mate, false);
        assertThat(putMinutes(1, "A", "[]").getStatus()).isEqualTo(403);

        currentMember.signIn(roomId, owner, true);
        jdbc.update("update meeting_minutes set state = 'CONFIRMED', confirmed_by_member_id = ?, "
                + "confirmed_at = now() where meeting_id = ?", owner, meetingId);
        MockHttpServletResponse res = putMinutes(1, "A", "[]");
        assertThat(res.getStatus()).isEqualTo(409);
        assertThat(body(res).get("code")).isEqualTo("INVALID_STATE");
    }

    @Test
    @DisplayName("A050: 다른 회의의 발언 id를 근거로 달면 400")
    void foreignUtteranceRejected() throws Exception {
        minutes(meetingId, "원본", "DRAFT");
        long otherRoom = VoteRows.room(jdbc);
        long foreign = creation.createScheduled(otherRoom, STARTS, ENDS, List.of(VoteRows.owner(jdbc, otherRoom)));
        long foreignUtterance = utterance(foreign, speaker(foreign, "S0"), 1);

        MockHttpServletResponse res = putMinutes(1, "A", "[{\"text\":\"결정\",\"status\":\"DECIDED\","
                + "\"sourceUtteranceIds\":[\"" + foreignUtterance + "\"]}]");

        assertThat(res.getStatus()).isEqualTo(400);
        assertThat(body(res).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(jdbc.queryForObject("select version from meeting_minutes where meeting_id = ?", Integer.class,
                meetingId)).isEqualTo(1);
    }

    @Test
    @DisplayName("A050: 결정은 전체 교체한다(id 있으면 수정, 없으면 추가, 빠진 것은 삭제)")
    @SuppressWarnings("unchecked")
    void decisionsAreReplaced() throws Exception {
        long u1 = utterance(meetingId, speaker(meetingId, "S0"), 1);
        long keep = decision(meetingId, "유지할 결정", "DECIDED", "[]");
        long drop = decision(meetingId, "지울 결정", "DEFERRED", "[]");
        minutes(meetingId, "원본", "DRAFT");

        MockHttpServletResponse res = putMinutes(1, "원본", "[{\"id\":\"" + keep + "\",\"text\":\"고친 결정\","
                + "\"status\":\"DEFERRED\",\"sourceUtteranceIds\":[\"" + u1 + "\"]},"
                + "{\"text\":\"새 결정\",\"status\":\"DECIDED\",\"sourceUtteranceIds\":[]}]");

        assertThat(res.getStatus()).isEqualTo(200);
        List<Map<String, Object>> decisions = (List<Map<String, Object>>) body(res).get("decisions");
        assertThat(decisions).extracting(d -> d.get("text")).containsExactly("고친 결정", "새 결정");
        assertThat(decisions.get(0).get("id")).isEqualTo(String.valueOf(keep));
        assertThat(decisions.get(0).get("status")).isEqualTo("DEFERRED");
        assertThat(decisions.get(0).get("sourceUtteranceIds")).isEqualTo(List.of(String.valueOf(u1)));
        assertThat(jdbc.queryForObject("select count(*) from decisions where id = ?", Integer.class, drop))
                .isZero();
        assertThat(jdbc.queryForObject("select count(*) from decisions where meeting_id = ?", Integer.class,
                meetingId)).isEqualTo(2);
    }

    @Test
    @DisplayName("A050: 지워지는 결정을 충돌 결정으로 가리키는 결정이 남거나 함께 지워져도 500이 아니라 200이다")
    void deletingConflictTargetIsSafe() throws Exception {
        minutes(meetingId, "원본", "DRAFT");
        long x = decision(meetingId, "X", "DECIDED", "[]");
        long y = decision(meetingId, "Y", "DECIDED", "[]");
        jdbc.update("update decisions set conflicts_with_id = ? where id = ?", x, y);

        // Y는 남기고 X만 삭제: Y의 충돌 연결이 끊긴다
        MockHttpServletResponse keepY = putMinutes(1, "A", "[{\"id\":\"" + y
                + "\",\"text\":\"Y\",\"status\":\"DECIDED\",\"sourceUtteranceIds\":[]}]");
        assertThat(keepY.getStatus()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select conflicts_with_id from decisions where id = ?", Long.class, y)).isNull();

        // X와 Y를 함께 삭제(Y -> X 연결이 있는 상태에서)
        long x2 = decision(meetingId, "X2", "DECIDED", "[]");
        jdbc.update("update decisions set conflicts_with_id = ? where id = ?", x2, y);
        MockHttpServletResponse both = putMinutes(2, "B", "[]");
        assertThat(both.getStatus()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select count(*) from decisions where meeting_id = ?", Integer.class, meetingId))
                .isZero();
    }

    @Test
    @DisplayName("A050: 회의록이 없을 때 동시에 첫 저장을 하면 200은 정확히 하나, 나머지는 409")
    void concurrentFirstSave() throws Exception {
        int n = 4;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch ready = new CountDownLatch(n);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String summary = "처음" + i;
            results.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                return putMinutes(1, summary, "[]").getStatus();
            }));
        }
        ready.await();
        go.countDown();
        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> f : results) {
            statuses.add(f.get());
        }
        pool.shutdown();

        assertThat(statuses.stream().filter(c -> c == 200).count()).isEqualTo(1);
        assertThat(statuses.stream().filter(c -> c == 409).count()).isEqualTo(n - 1);
    }

    @Test
    @DisplayName("A050: 결정의 근거 발언 id가 중복되면 한 번만 저장한다")
    void duplicateSourceIdsAreDistinct() throws Exception {
        minutes(meetingId, "원본", "DRAFT");
        long speaker = jdbc.queryForObject("insert into meeting_speakers (meeting_id, speaker_key, mapping_source, "
                + "created_at, updated_at) values (?, 'S0', 'UNMAPPED', now(), now()) returning id", Long.class, meetingId);
        long u = jdbc.queryForObject("insert into utterances (meeting_id, speaker_id, start_ms, end_ms, text, sequence, "
                + "created_at, updated_at) values (?, ?, 0, 1, 't', 1, now(), now()) returning id", Long.class,
                meetingId, speaker);

        MockHttpServletResponse res = putMinutes(1, "A", "[{\"text\":\"x\",\"status\":\"DECIDED\","
                + "\"sourceUtteranceIds\":[\"" + u + "\",\"" + u + "\"]}]");

        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select source_utterance_ids::text from decisions where meeting_id = ?",
                String.class, meetingId)).isEqualTo("[" + u + "]");
    }

    @Test
    @DisplayName("A050: 이 회의에 없는 결정 id는 400, 알 수 없는 필드와 잘못된 본문은 400")
    void invalidBodies() throws Exception {
        minutes(meetingId, "원본", "DRAFT");
        assertThat(putMinutes(1, "A", "[{\"id\":\"999999\",\"text\":\"x\",\"status\":\"DECIDED\","
                + "\"sourceUtteranceIds\":[]}]").getStatus()).isEqualTo(400);
        assertThat(raw("{\"version\":1,\"summary\":\"a\",\"decisions\":[],\"x\":1}").getStatus()).isEqualTo(400);
        assertThat(raw("{\"version\":1,\"summary\":\"a\",\"decisions\":[{\"text\":\"x\",\"status\":\"DECIDED\","
                + "\"sourceUtteranceIds\":[],\"y\":1}]}").getStatus()).isEqualTo(400);
        assertThat(raw("{\"version\":1,\"summary\":\"a\",\"decisions\":[{\"text\":\" \",\"status\":\"DECIDED\","
                + "\"sourceUtteranceIds\":[]}]}").getStatus()).isEqualTo(400);
        assertThat(raw("{\"version\":1,\"summary\":\"a\",\"decisions\":[{\"text\":\"x\",\"status\":\"DONE\","
                + "\"sourceUtteranceIds\":[]}]}").getStatus()).isEqualTo(400);
        assertThat(raw("{\"version\":0,\"summary\":\"a\",\"decisions\":[]}").getStatus()).isEqualTo(400);
        assertThat(raw("{\"version\":1,\"decisions\":[]}").getStatus()).isEqualTo(400);
        assertThat(raw("{\"version\":1,\"summary\":\"a\"}").getStatus()).isEqualTo(400);
    }

    @Test
    @DisplayName("A050: 다른 방 회의는 404")
    void putOtherRoomMeeting() throws Exception {
        long otherRoom = VoteRows.room(jdbc);
        long foreign = creation.createScheduled(otherRoom, STARTS, ENDS, List.of(VoteRows.owner(jdbc, otherRoom)));
        MockHttpServletResponse res = mvc.perform(put("/api/v1/rooms/" + roomId + "/meetings/" + foreign
                + "/minutes").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":1,\"summary\":\"a\",\"decisions\":[]}")).andReturn().getResponse();
        assertThat(res.getStatus()).isEqualTo(404);
    }

    // ---------- A052 ----------

    @Test
    @DisplayName("A052: sequence 오름차순으로 페이지를 나누고 마지막 페이지의 nextCursor는 null")
    @SuppressWarnings("unchecked")
    void utterancePaging() throws Exception {
        long speaker = speaker(meetingId, "S0");
        for (int i = 1; i <= 5; i++) {
            utterance(meetingId, speaker, i);
        }
        currentMember.signIn(roomId, mate, false);

        Map<String, Object> p1 = body(get(roomId, meetingId, "/utterances?limit=2"));
        assertThat(p1).containsOnlyKeys("items", "nextCursor");
        List<Map<String, Object>> items1 = (List<Map<String, Object>>) p1.get("items");
        assertThat(items1).extracting(i -> i.get("sequence")).containsExactly(1, 2);
        assertThat(items1.get(0)).containsOnlyKeys("id", "speakerId", "startMs", "endMs", "text", "sequence");
        assertThat(p1.get("nextCursor")).isEqualTo("2");

        Map<String, Object> p2 = body(get(roomId, meetingId, "/utterances?limit=2&cursor=2"));
        assertThat(((List<Map<String, Object>>) p2.get("items"))).extracting(i -> i.get("sequence"))
                .containsExactly(3, 4);
        assertThat(p2.get("nextCursor")).isEqualTo("4");

        // 딱 맞게 끝나는 페이지(남은 것이 limit과 같음)는 nextCursor가 null이다
        Map<String, Object> p3 = body(get(roomId, meetingId, "/utterances?limit=1&cursor=4"));
        assertThat(((List<Map<String, Object>>) p3.get("items"))).extracting(i -> i.get("sequence"))
                .containsExactly(5);
        assertThat(p3.get("nextCursor")).isNull();

        // 기본 limit 20이라 한 번에 다 나온다
        Map<String, Object> all = body(get(roomId, meetingId, "/utterances"));
        assertThat(((List<?>) all.get("items"))).hasSize(5);
        assertThat(all.get("nextCursor")).isNull();
    }

    @Test
    @DisplayName("A052: 잘못된 cursor와 범위 밖 limit은 400, 다른 방 회의는 404, 비구성원은 403")
    void utteranceValidation() throws Exception {
        assertThat(get(roomId, meetingId, "/utterances?limit=0").getStatus()).isEqualTo(400);
        assertThat(get(roomId, meetingId, "/utterances?limit=101").getStatus()).isEqualTo(400);
        assertThat(get(roomId, meetingId, "/utterances?limit=100").getStatus()).isEqualTo(200);
        assertThat(get(roomId, meetingId, "/utterances?cursor=abc").getStatus()).isEqualTo(400);
        assertThat(get(roomId, meetingId, "/utterances?cursor=-1").getStatus()).isEqualTo(400);
        assertThat(get(roomId, meetingId + 9999, "/utterances").getStatus()).isEqualTo(404);
        currentMember.clear();
        assertThat(get(roomId, meetingId, "/utterances").getStatus()).isEqualTo(403);
    }

    // ---------- A053 ----------

    @Test
    @DisplayName("A053: 팀원을 지정하면 MANUAL, null이면 UNMAPPED")
    void mapSpeaker() throws Exception {
        long speaker = speaker(meetingId, "S0");
        currentMember.signIn(roomId, mate, false);

        MockHttpServletResponse mapped = putSpeaker(meetingId, speaker, "{\"memberId\":\"" + owner + "\"}");
        assertThat(mapped.getStatus()).isEqualTo(200);
        Map<String, Object> body = body(mapped);
        assertThat(body).containsOnlyKeys("id", "speakerKey", "memberId", "mappingSource");
        assertThat(body.get("memberId")).isEqualTo(String.valueOf(owner));
        assertThat(body.get("mappingSource")).isEqualTo("MANUAL");

        MockHttpServletResponse cleared = putSpeaker(meetingId, speaker, "{\"memberId\":null}");
        assertThat(cleared.getStatus()).isEqualTo(200);
        assertThat(body(cleared).get("memberId")).isNull();
        assertThat(body(cleared).get("mappingSource")).isEqualTo("UNMAPPED");
        assertThat(jdbc.queryForObject("select member_id from meeting_speakers where id = ?", Long.class, speaker))
                .isNull();
    }

    @Test
    @DisplayName("A053: 같은 팀원을 여러 화자에 연결할 수 있고, 확정된 회의록의 화자도 바꿀 수 있다")
    void sameMemberTwiceAndConfirmed() throws Exception {
        long s1 = speaker(meetingId, "S0");
        long s2 = speaker(meetingId, "S1");
        minutes(meetingId, "요약", "DRAFT");
        jdbc.update("update meeting_minutes set state = 'CONFIRMED', confirmed_by_member_id = ?, "
                + "confirmed_at = now() where meeting_id = ?", owner, meetingId);

        assertThat(putSpeaker(meetingId, s1, "{\"memberId\":\"" + mate + "\"}").getStatus()).isEqualTo(200);
        assertThat(putSpeaker(meetingId, s2, "{\"memberId\":\"" + mate + "\"}").getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("A053: 다른 방 팀원이나 나간 팀원은 400, 다른 회의의 화자는 404, 잘못된 본문은 400")
    void mapSpeakerRejections() throws Exception {
        long speaker = speaker(meetingId, "S0");
        long otherRoom = VoteRows.room(jdbc);
        long foreignMember = VoteRows.owner(jdbc, otherRoom);
        long left = VoteRows.member(jdbc, roomId, "퇴장", "LEFT");

        assertThat(putSpeaker(meetingId, speaker, "{\"memberId\":\"" + foreignMember + "\"}").getStatus())
                .isEqualTo(400);
        assertThat(putSpeaker(meetingId, speaker, "{\"memberId\":\"" + left + "\"}").getStatus()).isEqualTo(400);

        long foreignMeeting = creation.createScheduled(otherRoom, STARTS, ENDS, List.of(foreignMember));
        long foreignSpeaker = speaker(foreignMeeting, "S0");
        assertThat(putSpeaker(meetingId, foreignSpeaker, "{\"memberId\":null}").getStatus()).isEqualTo(404);
        assertThat(putSpeaker(meetingId, speaker + 9999, "{\"memberId\":null}").getStatus()).isEqualTo(404);

        assertThat(putSpeaker(meetingId, speaker, "{}").getStatus()).isEqualTo(400);
        assertThat(putSpeaker(meetingId, speaker, "{\"memberId\":\"abc\"}").getStatus()).isEqualTo(400);
        assertThat(putSpeaker(meetingId, speaker, "{\"memberId\":5}").getStatus()).isEqualTo(400);
        assertThat(putSpeaker(meetingId, speaker, "{\"memberId\":null,\"x\":1}").getStatus()).isEqualTo(400);

        currentMember.clear();
        assertThat(putSpeaker(meetingId, speaker, "{\"memberId\":null}").getStatus()).isEqualTo(403);
    }

    // ---------- 도우미 ----------

    private long speaker(long meeting, String key) {
        return jdbc.queryForObject("insert into meeting_speakers (meeting_id, speaker_key, mapping_source, "
                + "created_at, updated_at) values (?, ?, 'UNMAPPED', now(), now()) returning id", Long.class,
                meeting, key);
    }

    private long utterance(long meeting, long speaker, int sequence) {
        return jdbc.queryForObject("insert into utterances (meeting_id, speaker_id, start_ms, end_ms, text, "
                + "sequence, created_at, updated_at) values (?, ?, ?, ?, ?, ?, now(), now()) returning id",
                Long.class, meeting, speaker, sequence * 1000, sequence * 1000 + 900, "발언" + sequence, sequence);
    }

    private long decision(long meeting, String text, String status, String sourceIds) {
        return jdbc.queryForObject("insert into decisions (meeting_id, text, status, source_utterance_ids, "
                + "confirmed, created_at, updated_at) values (?, ?, ?, ?::jsonb, false, now(), now()) returning id",
                Long.class, meeting, text, status, sourceIds);
    }

    private void minutes(long meeting, String summary, String state) {
        jdbc.update("insert into meeting_minutes (meeting_id, summary, task_candidates, state, version, "
                + "created_at, updated_at) values (?, ?, ?::jsonb, ?, 1, now(), now())", meeting, summary,
                "[{\"candidateKey\":\"c1\",\"existingTaskId\":null,\"title\":\"자료 조사\",\"description\":\"\","
                        + "\"volunteerMemberId\":null,\"dueAt\":null,\"requiredSkills\":[\"검색\"],"
                        + "\"estimatedMinutes\":90,\"stepTexts\":[],\"rubricItemIds\":[]}]", state);
    }

    private MockHttpServletResponse get(long room, long meeting, String suffix) throws Exception {
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/rooms/" + room + "/meetings/" + meeting + suffix)).andReturn()
                .getResponse();
    }

    private MockHttpServletResponse putMinutes(int version, String summary, String decisionsJson) throws Exception {
        return raw("{\"version\":" + version + ",\"summary\":\"" + summary + "\",\"decisions\":" + decisionsJson
                + "}");
    }

    private MockHttpServletResponse raw(String content) throws Exception {
        return mvc.perform(put("/api/v1/rooms/" + roomId + "/meetings/" + meetingId + "/minutes")
                .contentType(MediaType.APPLICATION_JSON).content(content)).andReturn().getResponse();
    }

    private MockHttpServletResponse putSpeaker(long meeting, long speaker, String content) throws Exception {
        return mvc.perform(put("/api/v1/rooms/" + roomId + "/meetings/" + meeting + "/speakers/" + speaker)
                .contentType(MediaType.APPLICATION_JSON).content(content)).andReturn().getResponse();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> body(MockHttpServletResponse response) throws Exception {
        return json.readValue(response.getContentAsString(StandardCharsets.UTF_8), Map.class);
    }
}
