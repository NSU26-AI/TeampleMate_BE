/*
 * 회의 -> 녹음 정리 -> 회의록 -> 확정 -> 할 일 -> 기억 색인까지 한 줄로 이어 보는 통합 시나리오(이슈 #91 Task 10b).
 *
 * 시연 흐름 1번(회의록 확정 -> 할 일 생성 -> 담당 제안)의 앞부분이다. 개별 API 테스트는 각자 옆 단계를 가짜로 채우지만,
 * 이 테스트는 실제 HTTP 경계(MockMvc)와 실제 비동기 파이프라인, 실제 PostgreSQL(pgvector)을 그대로 통과시켜
 * "단계 사이의 이음새"에서만 생기는 결함을 잡는다. 예를 들면 다음과 같다.
 *  - 파이프라인이 만든 회의록을 A049 조회·A050 수정·A051 확정이 다른 모양으로 읽는 것
 *  - 확정이 할 일은 만들었는데 MINUTES_READY 실행이나 기억 색인이 빠지거나 두 번 생기는 것
 *  - 같은 Idempotency-Key 재요청이 할 일·실행을 늘리는 것
 *  - 미체크 참석자가 출석 통계의 지각 비율 분모에 섞이는 것, 다른 방 기억이 검색에 나오는 것
 *
 * 바깥 의존은 모두 Fake다(네트워크 없음): AI 전사·추출(FakeAiMeetingClient), 임베딩(FakeEmbeddingClient),
 * 작업 기록(FakeMeetingJobPort), 오브젝트 저장소(TestObjectStorage), 현재 구성원·방 시계(Fake*Port).
 * 시간은 FakeRoomClockPort로 고정해서 출석 판정(정시·지각·미체크)이 매번 같게 나오게 한다.
 */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.jayway.jsonpath.JsonPath;
import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.file.TestObjectStorage;
import com.teamplemate.meeting.port.ExtractedMinutes;
import com.teamplemate.meeting.port.FakeAiMeetingClient;
import com.teamplemate.meeting.port.FakeEmbeddingClient;
import com.teamplemate.meeting.port.FakeMeetingJobPort;
import com.teamplemate.meeting.port.Transcript;
import com.teamplemate.meeting.service.MeetingCreationService;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import com.teamplemate.vote.VoteRows;
import jakarta.servlet.Filter;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.boot.web.servlet.ServletContextInitializerBeans;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@Import({PostgresTestConfig.class, BFakePortConfig.class, TestObjectStorage.Config.class})
@TestPropertySource(properties = "teamplemate.internal.service-token=" + MeetingEndToEndTest.TOKEN)
class MeetingEndToEndTest {

    static final String TOKEN = "test-internal-service-token";

    // 방 시간대(Asia/Seoul)로 2026-12-16 10:00 ~ 11:00 회의
    private static final Instant STARTS = Instant.parse("2026-12-16T01:00:00Z");
    private static final Instant ENDS = Instant.parse("2026-12-16T02:00:00Z");
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    private static final String DECISION_1 = "발표는 금요일에 한다";
    private static final String DECISION_2 = "자료 조사 범위는 다음에 정한다";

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
    private FakeMeetingJobPort jobs;
    @Autowired
    private FakeAiMeetingClient ai;
    @Autowired
    private FakeEmbeddingClient embeddings;
    @Autowired
    private TestObjectStorage storage;
    // 보안 필터 체인이 모두 붙은 MockMvc(파일 업로드는 Bearer 토큰 인증이 필요하다)
    @Autowired
    private MockMvc secured;
    @Autowired
    private UserService users;
    @Autowired
    private AccessTokens tokens;

    // 일반 API용(보안 필터 없음, 다른 meeting 테스트와 같은 방식)
    private MockMvc mvc;
    // 내부 도구용(서비스 토큰 필터를 거친다)
    private MockMvc filtered;
    private long roomId;
    private long owner;
    private long mate;
    private long third;
    private long meetingId;
    private long uploaderUserId;

    @BeforeEach
    void seed() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        filtered = mockMvcWithFilters(context);
        VoteRows.clear(jdbc);
        currentMember.clear();
        clock.clear();
        jobs.clear();
        ai.clear();
        embeddings.clear();
        storage.reset();
        roomId = VoteRows.room(jdbc);
        owner = VoteRows.owner(jdbc, roomId);
        mate = VoteRows.member(jdbc, roomId, "나영", "ACTIVE");
        third = VoteRows.member(jdbc, roomId, "다은", "ACTIVE");
        // 1단계: 참석자 3명 회의. 시각은 방 시계 기준으로 "회의 시작 직후"부터 흘러가게 고정한다
        meetingId = creation.createScheduled(roomId, STARTS, ENDS, List.of(owner, mate, third));
        clock.setRoomZone(roomId, SEOUL);
        clock.setRoomNow(roomId, STARTS.minusSeconds(300));
        uploaderUserId = users.signIn("e2e-" + UUID.randomUUID(), "시나리오");
    }

    @AfterEach
    void drain() throws Exception {
        SecurityContextHolder.clearContext();
        // 비동기 파이프라인이 닫힌 뒤에 다음 테스트가 테이블을 비우도록 기다린다
        long deadline = System.currentTimeMillis() + 10_000;
        while (jobs.all().stream().anyMatch(j -> !j.finished()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
    }

    @Test
    @DisplayName("회의 생성부터 녹음 정리, 회의록 수정, 확정, 할 일 생성, 기억 검색, 출석 통계까지 한 흐름으로 이어진다")
    @SuppressWarnings("unchecked")
    void meetingToTasksScenario() throws Exception {
        // 사전: AI가 돌려줄 결과. 발언 4개, 화자 2명, 결정 2개(DECIDED 1, DEFERRED 1), 할 일 후보 2개
        ai.setTranscript(new Transcript("fake-stt-e2e",
                List.of(new Transcript.Speaker("SPEAKER_00"), new Transcript.Speaker("SPEAKER_01")),
                List.of(new Transcript.Utterance("SPEAKER_00", 0, 1000, "발표는 금요일이 좋겠어요"),
                        new Transcript.Utterance("SPEAKER_01", 1000, 2000, "좋아요 그렇게 해요"),
                        new Transcript.Utterance("SPEAKER_00", 2000, 3000, "자료 조사는 제가 맡을게요"),
                        new Transcript.Utterance("SPEAKER_01", 3000, 4000, "조사 범위는 다음에 정해요"))));
        ai.setExtracted(new ExtractedMinutes("발표 일정과 자료 조사 범위를 논의했다",
                List.of(new ExtractedMinutes.Decision(DECISION_1, "DECIDED", List.of(0, 1)),
                        new ExtractedMinutes.Decision(DECISION_2, "DEFERRED", List.of(3))),
                List.of(new ExtractedMinutes.TaskCandidate("c1", "자료 조사", null, "SPEAKER_00", "2026-12-20",
                                List.of("검색"), 120, List.of("자료 찾기", "정리"), List.of(2)),
                        // 자원한 사람이 없고 마감·추정도 비어 있는 후보: 확정 때 기본값이 들어가야 한다
                        new ExtractedMinutes.TaskCandidate("c2", "발표 준비", null, null, null, List.of(), null,
                                List.of(), List.of(0)))));
        // 임베딩 벡터: 질문 Q와 결정1은 같은 방향, 결정2는 직교, 발언은 또 다른 축이라 순서가 손으로 정해진다
        embeddings.register("Q", 1f, 0f, 0f, 0f);
        embeddings.register(DECISION_1, 1f, 0f, 0f, 0f);
        embeddings.register(DECISION_2, 0f, 1f, 0f, 0f);
        for (String text : List.of("발표는 금요일이 좋겠어요", "좋아요 그렇게 해요", "자료 조사는 제가 맡을게요",
                "조사 범위는 다음에 정해요")) {
            embeddings.register(text, 0f, 0f, 1f, 0f);
        }

        // 2단계: 안건 수정(A044, 방장). createScheduled가 만든 회의의 version은 1이다
        currentMember.signIn(roomId, owner, true);
        MockHttpServletResponse agenda = mvc.perform(put(meetingUrl("/agenda"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":1,\"items\":[{\"text\":\"발표 일정\"},{\"text\":\"자료 조사\"}]}"))
                .andReturn().getResponse();
        assertThat(agenda.getStatus()).as("A044 안건 수정").isEqualTo(200);
        assertThat(body(agenda).get("version")).isEqualTo(2);

        // 3단계: 3명 모두 녹음 동의, 방장은 정시, 나영은 11분 늦게 출석, 다은은 출석 체크를 하지 않는다
        for (long member : new long[] {owner, mate, third}) {
            currentMember.signIn(roomId, member, member == owner);
            clock.setRoomNow(roomId, STARTS.minusSeconds(120));
            assertThat(sendPut(mvc, meetingUrl("/participants/me/recording-consent"), "{\"consent\":true}").getStatus())
                    .as("A046 동의").isEqualTo(200);
        }
        currentMember.signIn(roomId, owner, true);
        clock.setRoomNow(roomId, STARTS.plusSeconds(60));
        assertThat(body(sendPut(mvc, meetingUrl("/participants/me/attendance"), null)).get("attendanceStatus"))
                .isEqualTo("ON_TIME");
        currentMember.signIn(roomId, mate, false);
        clock.setRoomNow(roomId, STARTS.plusSeconds(660));
        assertThat(body(sendPut(mvc, meetingUrl("/participants/me/attendance"), null)).get("attendanceStatus"))
                .isEqualTo("LATE");

        // 회의가 끝난 뒤 현황(A045): 정시, 지각, 끝났는데도 체크가 없는 사람은 UNKNOWN(지각이 아니다)
        clock.setRoomNow(roomId, ENDS.plusSeconds(60));
        MockHttpServletResponse participants = mvc.perform(get(meetingUrl("/participants"))).andReturn()
                .getResponse();
        assertThat(participants.getStatus()).isEqualTo(200);
        Map<String, String> statusByMember = new LinkedHashMap<>();
        for (Map<String, Object> p : (List<Map<String, Object>>) json.readValue(
                participants.getContentAsString(StandardCharsets.UTF_8), List.class)) {
            assertThat(p.get("recordingConsented")).isEqualTo(true);
            statusByMember.put((String) p.get("memberId"), (String) p.get("attendanceStatus"));
        }
        assertThat(statusByMember).containsEntry(String.valueOf(owner), "ON_TIME")
                .containsEntry(String.valueOf(mate), "LATE").containsEntry(String.valueOf(third), "UNKNOWN");

        // 4단계: 녹음 업로드(유효한 m4a 서명 바이트, 가짜 저장소) -> 201, 응답에 저장 경로가 없다
        currentMember.signIn(roomId, owner, true);
        MockHttpServletResponse upload = secured.perform(multipart("/api/v1/files")
                .file(new MockMultipartFile("file", "회의.m4a", "audio/mp4",
                        new byte[] {0, 0, 0, 0x20, 'f', 't', 'y', 'p', 'M', '4', 'A', ' '}))
                .param("kind", "RECORDING").param("roomId", String.valueOf(roomId))
                .header("Authorization", "Bearer " + tokens.issue(uploaderUserId).accessToken())
                .header("Idempotency-Key", UUID.randomUUID().toString())).andReturn().getResponse();
        assertThat(upload.getStatus()).as("녹음 업로드 " + upload.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(201);
        assertThat(upload.getContentAsString(StandardCharsets.UTF_8)).doesNotContain("recordings/");
        long fileId = Long.parseLong((String) body(upload).get("id"));
        assertThat(storage.puts.get()).isEqualTo(1);

        // 5단계: 녹음 정리 시작(A048). 컨트롤러가 요청자를 JWT subject(사용자 ID)에서 읽는다
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").subject(String.valueOf(uploaderUserId)).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        MockHttpServletResponse started = mvc.perform(post(meetingUrl("/recording-processes"))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content("{\"fileId\":\"" + fileId + "\"}"))
                .andReturn().getResponse();
        assertThat(started.getStatus()).as("A048 시작").isEqualTo(202);
        assertThat(body(started)).containsOnlyKeys("jobId", "status", "pollAfterMs");
        assertThat(body(started).get("pollAfterMs")).isEqualTo(2000);
        long jobId = Long.parseLong((String) body(started).get("jobId"));
        // @Async 파이프라인이 끝날 때까지 기다린다(최대 10초)
        FakeMeetingJobPort.Job job = jobs.job(jobId);
        long deadline = System.currentTimeMillis() + 10_000;
        while (!job.finished() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertThat(job.status).as("작업 오류 코드=" + job.errorCode).isEqualTo("SUCCEEDED");
        assertThat(job.stages).containsExactly("CONVERT", "STT", "EXTRACT", "ASSIGN");
        assertThat(jdbc.queryForObject("select status from meetings where id = ?", String.class, meetingId))
                .isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select phase from rooms where id = ?", String.class, roomId))
                .isEqualTo("IN_PROGRESS");
        // 확정 전에는 기억 색인이 없다(초안 결정이 검색에 새면 안 된다)
        assertThat(count("memory_chunks")).isZero();

        // 6단계: 회의록 조회(A049)와 발언 기록(A052)
        Map<String, Object> draft = body(mvc.perform(get(meetingUrl("/minutes"))).andReturn().getResponse());
        assertThat(draft.get("state")).isEqualTo("DRAFT");
        assertThat(draft.get("version")).isEqualTo(1);
        assertThat((List<?>) draft.get("decisions")).hasSize(2);
        List<Map<String, Object>> speakers = (List<Map<String, Object>>) draft.get("speakers");
        assertThat(speakers).hasSize(2).allSatisfy(s -> assertThat(s.get("mappingSource")).isEqualTo("UNMAPPED"));
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) draft.get("taskCandidates");
        assertThat(candidates).extracting(c -> c.get("candidateKey")).containsExactly("c1", "c2");
        Map<String, Object> utterancePage = body(mvc.perform(get(meetingUrl("/utterances"))).andReturn()
                .getResponse());
        List<Map<String, Object>> utterances = (List<Map<String, Object>>) utterancePage.get("items");
        assertThat(utterances).extracting(u -> u.get("text")).containsExactly("발표는 금요일이 좋겠어요",
                "좋아요 그렇게 해요", "자료 조사는 제가 맡을게요", "조사 범위는 다음에 정해요");
        assertThat(utterances).extracting(u -> u.get("sequence")).containsExactly(1, 2, 3, 4);

        // 7단계: 화자 매핑(A053). 첫 화자를 나영에게 수동으로 연결한다
        String speaker0 = (String) speakers.stream().filter(s -> "SPEAKER_00".equals(s.get("speakerKey")))
                .findFirst().orElseThrow().get("id");
        MockHttpServletResponse mapped = mvc.perform(put(meetingUrl("/speakers/" + speaker0))
                .contentType(MediaType.APPLICATION_JSON).content("{\"memberId\":\"" + mate + "\"}"))
                .andReturn().getResponse();
        assertThat(mapped.getStatus()).as("A053 화자 매핑").isEqualTo(200);
        assertThat(body(mapped).get("mappingSource")).isEqualTo("MANUAL");
        assertThat(body(mapped).get("memberId")).isEqualTo(String.valueOf(mate));

        // 8단계: 회의록 수정(A050). 결정은 전체 교체이므로 id를 그대로 실어 보낸다. version 1 -> 2
        List<Map<String, Object>> decisions = (List<Map<String, Object>>) draft.get("decisions");
        // 응답의 conflictsWithId는 읽기 전용 필드라 입력 스키마에는 없다(모르는 필드는 400). 입력에 쓰는 필드만 남긴다
        List<Map<String, Object>> decisionInputs = decisions.stream().map(d -> {
            Map<String, Object> in = new LinkedHashMap<>();
            in.put("id", d.get("id"));
            in.put("text", d.get("text"));
            in.put("status", d.get("status"));
            in.put("sourceUtteranceIds", d.get("sourceUtteranceIds"));
            return in;
        }).toList();
        String decisionsJson = json.writeValueAsString(decisionInputs);
        MockHttpServletResponse edited = mvc.perform(put(meetingUrl("/minutes"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":1,\"summary\":\"고친 요약\",\"decisions\":" + decisionsJson + "}"))
                .andReturn().getResponse();
        assertThat(edited.getStatus()).as("A050 수정").isEqualTo(200);
        assertThat(body(edited).get("version")).isEqualTo(2);
        assertThat(body(edited).get("summary")).isEqualTo("고친 요약");
        assertThat((List<?>) body(edited).get("decisions")).hasSize(2);
        // 오래된 화면(version 1)으로 다시 저장하면 409
        MockHttpServletResponse stale = mvc.perform(put(meetingUrl("/minutes"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":1,\"summary\":\"낡은 화면\",\"decisions\":" + decisionsJson + "}"))
                .andReturn().getResponse();
        assertThat(stale.getStatus()).isEqualTo(409);
        assertThat(body(stale).get("code")).isEqualTo("VERSION_CONFLICT");

        // 9단계: 확정(A051, version 2, 후보 둘 다 수락) -> CONFIRMED, version 3
        String key = UUID.randomUUID().toString();
        MockHttpServletResponse confirmed = confirm(2, key);
        assertThat(confirmed.getStatus()).as("A051 확정").isEqualTo(200);
        assertThat(body(confirmed).get("state")).isEqualTo("CONFIRMED");
        assertThat(body(confirmed).get("version")).isEqualTo(3);

        // 할 일 2개: source=MEETING, 같은 회의, 후보별 기본값(방 시간대 마감 23:59:59, 비면 60분과 회의 종료 + 7일)
        assertThat(count("tasks")).isEqualTo(2);
        assertThat(count("tasks where source = 'MEETING' and meeting_id = " + meetingId)).isEqualTo(2);
        Map<String, Object> c1 = jdbc.queryForMap("select * from tasks where origin_candidate_key = 'c1'");
        assertThat(((java.sql.Timestamp) c1.get("due_at")).toInstant()).isEqualTo(Instant.parse("2026-12-20T14:59:59Z"));
        assertThat(c1.get("estimated_minutes")).isEqualTo(120);
        Map<String, Object> c2 = jdbc.queryForMap("select * from tasks where origin_candidate_key = 'c2'");
        assertThat(((java.sql.Timestamp) c2.get("due_at")).toInstant()).isEqualTo(Instant.parse("2026-12-23T02:00:00Z"));
        assertThat(c2.get("estimated_minutes")).isEqualTo(60);
        // 할 일 조회 API(A056)로도 두 건이 보인다
        Map<String, Object> taskPage = body(mvc.perform(get("/api/v1/rooms/" + roomId + "/tasks")).andReturn()
                .getResponse());
        assertThat(((List<Map<String, Object>>) taskPage.get("items"))).extracting(t -> t.get("title"))
                .containsExactlyInAnyOrder("자료 조사", "발표 준비");

        // 에이전트 실행(MINUTES_READY)이 정확히 1건, 키는 {meetingId}:{확정 요청 version}
        assertThat(count("agent_runs")).isEqualTo(1);
        Map<String, Object> run = jdbc.queryForMap("select * from agent_runs");
        assertThat(run.get("trigger_kind")).isEqualTo("MINUTES_READY");
        assertThat(run.get("trigger_key")).isEqualTo(meetingId + ":2");
        long runId = (Long) run.get("id");

        // 같은 키로 다시 보내면 같은 응답이고 할 일·실행·색인이 늘지 않는다
        MockHttpServletResponse replay = confirm(2, key);
        assertThat(replay.getStatus()).isEqualTo(200);
        assertThat(body(replay)).isEqualTo(body(confirmed));
        assertThat(count("tasks")).isEqualTo(2);
        assertThat(count("agent_runs")).isEqualTo(1);

        // 10단계: 확정 뒤 기억 색인(AFTER_COMMIT) -> 결정된(DECIDED) 결정 1건과 그 근거 발언 2개만 이 방·이 회의로 저장된다.
        // 미결(DEFERRED) 결정과 그 근거 발언은 색인하지 않는다
        assertThat(count("memory_chunks where source_type = 'DECISION'")).isEqualTo(1);
        assertThat(count("memory_chunks where source_type = 'UTTERANCE'")).isEqualTo(2);
        assertThat(count("memory_chunks where room_id <> " + roomId + " or meeting_id <> " + meetingId)).isZero();
        // 다른 방에 질문과 똑같은 방향의 청크를 심어 둬도 방 필터가 막아야 한다
        long otherRoom = VoteRows.room(jdbc);
        long otherMeeting = jdbc.queryForObject("insert into meetings (room_id, status, starts_at, ends_at, "
                + "version, created_at, updated_at) values (?, 'COMPLETED', ?, ?, 0, now(), now()) returning id",
                Long.class, otherRoom, java.sql.Timestamp.from(STARTS), java.sql.Timestamp.from(ENDS));
        jdbc.update("insert into memory_chunks (room_id, meeting_id, source_type, source_id, text, version, "
                + "embedding_model, embedding) values (?, ?, 'DECISION', 1, '남의 방 결정', 1, ?, '[1,0,0,0]'::vector)",
                otherRoom, otherMeeting, FakeEmbeddingClient.DEFAULT_MODEL);
        String hits = tool("search_memory", searchBody(runId, "Q")).getContentAsString(StandardCharsets.UTF_8);
        List<Map<String, Object>> found = JsonPath.read(hits, "$");
        assertThat(found).isNotEmpty();
        assertThat(found.get(0).get("text")).isEqualTo(DECISION_1);
        assertThat(found.get(0).get("sourceType")).isEqualTo("DECISION");
        assertThat(found).extracting(h -> h.get("meetingId")).containsOnly(String.valueOf(meetingId));
        assertThat(hits).doesNotContain("남의 방 결정");
        assertThat(found.stream().filter(h -> "DECISION".equals(h.get("sourceType"))).map(h -> h.get("text")))
                .containsExactly(DECISION_1);

        // 출석 통계(A097): 회의 1건, 관측 2명(정시·지각), 미체크 1명은 분모에서 빼고 따로 센다
        Map<String, Object> stats = JsonPath.read(tool("get_attendance_stats", statsBody(runId))
                .getContentAsString(StandardCharsets.UTF_8), "$");
        assertThat(stats.get("meetingCount")).isEqualTo(1);
        assertThat(stats.get("observedArrivalCount")).isEqualTo(2);
        assertThat(stats.get("unknownCount")).isEqualTo(1);
        assertThat(stats.get("lateCount")).isEqualTo(1);
    }

    // ---------- 도우미 ----------

    private String meetingUrl(String suffix) {
        return "/api/v1/rooms/" + roomId + "/meetings/" + meetingId + suffix;
    }

    private MockHttpServletResponse sendPut(MockMvc target, String url, String content) throws Exception {
        var request = put(url);
        if (content != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(content);
        }
        return target.perform(request).andReturn().getResponse();
    }

    // 후보 c1, c2 모두 수락하는 확정 요청
    private MockHttpServletResponse confirm(int version, String key) throws Exception {
        return mvc.perform(put(meetingUrl("/minutes/confirmation")).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + version + ",\"acceptedCandidateKeys\":[\"c1\",\"c2\"],"
                        + "\"existingTaskLinks\":[]}")).andReturn().getResponse();
    }

    private Map<String, Object> searchBody(long runId, String query) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", String.valueOf(runId));
        body.put("roomId", String.valueOf(roomId));
        body.put("query", query);
        body.put("limit", 10);
        return body;
    }

    private Map<String, Object> statsBody(long runId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", String.valueOf(runId));
        body.put("roomId", String.valueOf(roomId));
        body.put("from", "2026-12-16T00:00:00Z");
        body.put("to", "2026-12-16T23:59:59Z");
        return body;
    }

    // 내부 도구 호출. 서비스 토큰 필터를 거치고 200이어야 한다
    private MockHttpServletResponse tool(String name, Map<String, Object> body) throws Exception {
        MockHttpServletResponse response = filtered.perform(post("/internal/v1/tools/" + name)
                .header("Authorization", "Bearer " + TOKEN)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andReturn().getResponse();
        assertThat(response.getStatus()).as(name).isEqualTo(200);
        return response;
    }

    // 실행 서버처럼 보안·서비스 토큰 필터를 모두 붙인 MockMvc(MemorySearchToolApiTest와 같은 방식)
    private static MockMvc mockMvcWithFilters(WebApplicationContext context) {
        DefaultMockMvcBuilder builder = MockMvcBuilders.webAppContextSetup(context);
        for (ServletContextInitializer initializer : new ServletContextInitializerBeans(context)) {
            if (initializer instanceof FilterRegistrationBean<?> registration && registration.isEnabled()) {
                Filter filter = registration.getFilter();
                if (registration.getUrlPatterns().isEmpty()) {
                    builder.addFilters(filter);
                } else {
                    builder.addFilter(filter, registration.getUrlPatterns().toArray(String[]::new));
                }
            }
        }
        return builder.build();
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
