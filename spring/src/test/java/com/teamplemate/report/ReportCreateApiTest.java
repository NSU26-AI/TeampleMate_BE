/*
 * A081 기여 집계 스냅샷 생성(POST /api/v1/rooms/{roomId}/reports)의 수용 기준을 고정하는 통합 테스트(이슈 #68 Task 4).
 * 대상: ReportController, ReportService, 집계(ContributionAggregator)·해시(ReportHasher)와의 연결, 멱등.
 * 기준: API A081(OWNER, Idempotency-Key 필수, 201 Report, "과제 마무리 상태에서 코드 집계. 새 버전은 전원 확인 초기화.
 *       점수·순위·고충 내용 제외"), openapi ReportInput·Report·ReportMember(additionalProperties=false),
 *       PRD F-16(발언량·점수·순위·AI 평가·고충 내용·팀원 간 비교 금지), 계획 "새로 정한 것" 1(참석 m)·2(WRAP_UP·CLOSED 허용).
 *
 * 준비 방식: 방·팀원·회의 참석·닉네임은 A 도메인 소유라 Fake로 꾸미고(FakeCurrentMemberPort, FakeReportRoomPort,
 * FakeMeetingAttendancePort, FakeMemberDisplayNamePort, FakeRoomClockPort), 업무 이력(task_events)은 실제 DB에 SQL로 넣는다.
 * 인증은 Fake 포트가 대신하므로 MockMvc에 Authorization 헤더를 붙이지 않는다(기존 B 도메인 API 테스트와 같다).
 *
 * 시나리오(서울 시간대, 기간 2026-12-01 ~ 2026-12-14, 지금 2026-12-14 12:00Z)
 *   - 활성 팀원 10(방장)·11·12.
 *   - 업무 A: 11에게 처음 배정 후 기한 내 완료.
 *   - 업무 B: 12에게 처음 배정 후 11에게 넘김(HANDED_OVER, previous=12).
 *   - 회의 100: 10 참석, 11 불참(참석 예정자였음).
 *
 * 순서(방장 403 -> phase 409 -> 본문 400 -> 멱등 실행)도 여기서 고정한다. 이름·닉네임은 모두 시험용 가짜 값이다.
 */
package com.teamplemate.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.conversation.port.FakeMemberDisplayNamePort;
import com.teamplemate.report.port.AttendanceFact;
import com.teamplemate.report.port.FakeMeetingAttendancePort;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeReportRoomPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class ReportCreateApiTest {

    private static final long ROOM = 1L;
    private static final long OWNER = 10L;
    private static final long MATE_A = 11L;
    private static final long MATE_B = 12L;
    private static final Instant NOW = Instant.parse("2026-12-14T12:00:00Z");
    private static final String BODY = """
            {"courseName":"소프트웨어공학","periodStart":"2026-12-01","periodEnd":"2026-12-14"}""";

    private final JsonMapper json = new JsonMapper();
    private final MockMvc mvc;
    private final JdbcTemplate jdbc;
    private final FakeCurrentMemberPort currentMember;
    private final FakeReportRoomPort rooms;
    private final FakeMeetingAttendancePort attendance;
    private final FakeMemberDisplayNamePort names;
    private final FakeRoomClockPort clock;

    @Autowired
    ReportCreateApiTest(WebApplicationContext context, JdbcTemplate jdbc, FakeCurrentMemberPort currentMember,
            FakeReportRoomPort rooms, FakeMeetingAttendancePort attendance, FakeMemberDisplayNamePort names,
            FakeRoomClockPort clock) {
        this.mvc = MockMvcBuilders.webAppContextSetup(context).build();
        this.jdbc = jdbc;
        this.currentMember = currentMember;
        this.rooms = rooms;
        this.attendance = attendance;
        this.names = names;
        this.clock = clock;
    }

    // 컨텍스트와 컨테이너를 테스트끼리 함께 쓰므로 매번 DB와 Fake를 같은 상태로 되돌린다
    @BeforeEach
    void reset() {
        jdbc.execute("truncate table report_confirmations, report_snapshots, task_events, task_steps, "
                + "task_assignments, task_rubric_links, tasks restart identity cascade");
        currentMember.clear();
        rooms.clear();
        attendance.clear();
        names.clear();
        clock.clear();

        currentMember.signIn(ROOM, OWNER, true);
        rooms.setRoom(ROOM, "시험팀", "WRAP_UP", ZoneId.of("Asia/Seoul"));
        rooms.setActiveMembers(ROOM, List.of(OWNER, MATE_A, MATE_B));
        clock.setRoomNow(ROOM, NOW);
        clock.setRoomZone(ROOM, ZoneId.of("Asia/Seoul"));
        names.setName(ROOM, OWNER, "방장별명");
        names.setName(ROOM, MATE_A, "팀원일");
        names.setName(ROOM, MATE_B, "팀원이");
        attendance.setAttendance(ROOM, List.of(new AttendanceFact(100L, OWNER, true),
                new AttendanceFact(100L, MATE_A, false)));
        seedTaskEvents();
    }

    // ---------------------------------------------------------------------------
    // 정상 경로
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("방장이 만들면 201이고 AWAITING_CONFIRMATIONS, version 1, 과목명·팀명·기간·pdfFileId null이며 집계 값이 담긴다")
    void 방장이_만들면_집계가_담긴_201() throws Exception {
        JsonNode report = created(create(ROOM, BODY, key()));

        assertThat(report.get("id").asString()).matches("^[1-9][0-9]*$");
        assertThat(report.get("version").asInt()).isEqualTo(1);
        assertThat(report.get("status").asString()).isEqualTo("AWAITING_CONFIRMATIONS");
        assertThat(report.get("contentHash").asString()).hasSize(64);
        assertThat(report.get("courseName").asString()).isEqualTo("소프트웨어공학");
        // 팀명은 rooms.name이다(계획 "새로 정한 것" 4)
        assertThat(report.get("teamName").asString()).isEqualTo("시험팀");
        assertThat(report.get("periodStart").asString()).isEqualTo("2026-12-01");
        assertThat(report.get("periodEnd").asString()).isEqualTo("2026-12-14");
        // snapshotAt은 방 기준 "지금"이다(offset 포함 ISO 8601). 같은 순간이면 표기 offset은 따지지 않는다
        assertThat(java.time.OffsetDateTime.parse(report.get("snapshotAt").asString()).toInstant()).isEqualTo(NOW);
        assertThat(report.get("pdfFileId").isNull()).isTrue();

        JsonNode owner = member(report, OWNER);
        assertThat(owner.get("nickname").asString()).isEqualTo("방장별명");
        assertThat(owner.get("attendedMeetings").asInt()).isEqualTo(1);
        assertThat(owner.get("totalMeetings").asInt()).isEqualTo(1);

        JsonNode a = member(report, MATE_A);
        assertThat(a.get("nickname").asString()).isEqualTo("팀원일");
        assertThat(ids(a, "initialTaskIds")).containsExactly(taskId("업무A"));
        assertThat(ids(a, "receivedTaskIds")).containsExactly(taskId("업무B"));
        assertThat(ids(a, "completedOnTimeTaskIds")).containsExactly(taskId("업무A"));
        assertThat(ids(a, "completedLateTaskIds")).isEmpty();
        assertThat(a.get("attendedMeetings").asInt()).isZero();
        assertThat(a.get("totalMeetings").asInt()).isEqualTo(1);
        assertThat(a.get("evidenceEventIds")).isNotEmpty();
        // 만든 직후에는 설명도 확인도 없다
        assertThat(a.get("explanation").isNull()).isTrue();
        assertThat(a.get("confirmed").asBoolean()).isFalse();

        JsonNode b = member(report, MATE_B);
        assertThat(ids(b, "initialTaskIds")).containsExactly(taskId("업무B"));
        assertThat(ids(b, "handedOverTaskIds")).containsExactly(taskId("업무B"));
        // 참석 예정자로 기록된 회의가 없는 팀원은 0/0이다
        assertThat(b.get("totalMeetings").asInt()).isZero();
    }

    @Test
    @DisplayName("응답은 openapi 필드만 가진다: Report 11개, ReportMember 12개(additionalProperties=false)")
    void 응답_필드는_openapi와_정확히_같다() throws Exception {
        JsonNode report = created(create(ROOM, BODY, key()));

        assertThat(report.propertyNames()).containsExactlyInAnyOrder("id", "version", "contentHash", "status",
                "courseName", "teamName", "periodStart", "periodEnd", "snapshotAt", "members", "pdfFileId");
        for (JsonNode m : report.get("members")) {
            assertThat(m.propertyNames()).containsExactlyInAnyOrder("memberId", "nickname", "initialTaskIds",
                    "receivedTaskIds", "completedOnTimeTaskIds", "completedLateTaskIds", "handedOverTaskIds",
                    "attendedMeetings", "totalMeetings", "evidenceEventIds", "explanation", "confirmed");
        }
    }

    @Test
    @DisplayName("응답과 저장된 스냅샷 어디에도 score·rank·ranking·speech·complaint 키가 없다(PRD F-16)")
    void 점수_순위_발언량_고충_키가_없다() throws Exception {
        JsonNode report = created(create(ROOM, BODY, key()));
        String stored = jdbc.queryForObject("select snapshot::text from report_snapshots", String.class);

        for (String text : List.of(report.toString(), stored)) {
            for (String forbidden : List.of("score", "rank", "ranking", "speech", "complaint")) {
                assertThat(keys(json.readTree(text))).as("금지 키 " + forbidden)
                        .noneMatch(k -> k.toLowerCase().contains(forbidden));
            }
        }
    }

    @Test
    @DisplayName("과제 마무리 상태(WRAP_UP, CLOSED)에서는 만들 수 있다")
    void 마무리_상태에서는_만들_수_있다() throws Exception {
        for (String phase : List.of("WRAP_UP", "CLOSED")) {
            rooms.setRoom(ROOM, "시험팀", phase, ZoneId.of("Asia/Seoul"));
            create(ROOM, BODY, key()).andExpect(status().isCreated());
        }
    }

    @Test
    @DisplayName("확인 대상(required_member_ids)은 만든 시점의 ACTIVE 멤버다. 나중에 탈퇴해도 이미 만든 버전은 안 바뀌고 새 버전은 반영한다")
    void 확인_대상은_생성_시점의_활성_멤버() throws Exception {
        create(ROOM, BODY, key()).andExpect(status().isCreated());
        // 팀원 12가 나갔다
        rooms.setActiveMembers(ROOM, List.of(OWNER, MATE_A));
        create(ROOM, BODY, key()).andExpect(status().isCreated());

        assertThat(requiredMemberIds(1)).containsExactlyInAnyOrder(OWNER, MATE_A, MATE_B);
        assertThat(requiredMemberIds(2)).containsExactlyInAnyOrder(OWNER, MATE_A);
    }

    @Test
    @DisplayName("탈퇴한 팀원(활성 목록에 없음)의 업무 기록도 응답에 남고, 확인 대상에는 들어가지 않는다")
    void 탈퇴한_팀원의_업무_기록도_응답에_남는다() throws Exception {
        long left = 13L;
        names.setName(ROOM, left, "탈퇴팀원");
        long c = task("업무C", "2026-12-10T00:00:00Z");
        event(c, OWNER, "ASSIGNED", "{\"assigneeMemberId\":" + left + ",\"dueAt\":\"2026-12-10T00:00:00Z\"}",
                "2026-12-03T01:00:00Z");
        event(c, left, "COMPLETED", "{}", "2026-12-04T01:00:00Z");

        JsonNode report = created(create(ROOM, BODY, key()));

        JsonNode x = member(report, left);
        assertThat(x.get("nickname").asString()).isEqualTo("탈퇴팀원");
        assertThat(ids(x, "initialTaskIds")).containsExactly(taskId("업무C"));
        assertThat(ids(x, "completedOnTimeTaskIds")).containsExactly(taskId("업무C"));
        assertThat(x.get("confirmed").asBoolean()).isFalse();
        assertThat(requiredMemberIds(1)).containsExactlyInAnyOrder(OWNER, MATE_A, MATE_B);
    }

    // ---------------------------------------------------------------------------
    // 버전
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("두 번째 생성은 version 2이고 1번은 SUPERSEDED가 되며 전원 확인이 초기화된다")
    void 재생성하면_버전이_늘고_이전_것은_SUPERSEDED() throws Exception {
        JsonNode first = created(create(ROOM, BODY, key()));
        // 1번에서 팀원 11이 이미 확인한 상태를 만든다
        jdbc.update("""
                insert into report_confirmations (report_id, member_id, explanation, confirmed_at, content_hash,
                                                  created_at, updated_at)
                values (?, ?, '내 설명', ?::timestamptz, ?, now(), now())
                """, Long.parseLong(first.get("id").asString()), MATE_A, "2026-12-14T00:00:00Z",
                first.get("contentHash").asString());

        JsonNode second = created(create(ROOM, BODY, key()));

        assertThat(second.get("version").asInt()).isEqualTo(2);
        assertThat(second.get("status").asString()).isEqualTo("AWAITING_CONFIRMATIONS");
        assertThat(second.get("id").asString()).isNotEqualTo(first.get("id").asString());
        assertThat(statusOf(first.get("id").asString())).isEqualTo("SUPERSEDED");
        assertThat(statusOf(second.get("id").asString())).isEqualTo("AWAITING_CONFIRMATIONS");
        // 새 버전에는 확인한 사람이 없다
        for (JsonNode m : second.get("members")) {
            assertThat(m.get("confirmed").asBoolean()).isFalse();
            assertThat(m.get("explanation").isNull()).isTrue();
        }
        assertThat(jdbc.queryForObject(
                "select count(*) from report_confirmations where report_id = ? and confirmed_at is not null",
                Integer.class, Long.parseLong(second.get("id").asString()))).isZero();
    }

    @Test
    @DisplayName("서로 다른 Idempotency-Key로 동시에 두 번 만들어도 둘 다 201이고 version 1·2가 생기며 1번은 SUPERSEDED이다(UNIQUE 충돌이 500으로 새지 않는다)")
    void 다른_키로_동시에_만들어도_버전이_1_2로_나뉜다() throws Exception {
        for (int round = 0; round < 3; round++) {
            jdbc.execute("truncate table report_confirmations, report_snapshots restart identity cascade");
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            try {
                List<Future<Integer>> results = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    Callable<Integer> task = () -> {
                        ready.countDown();
                        go.await();
                        return create(ROOM, BODY, key()).andReturn().getResponse().getStatus();
                    };
                    results.add(pool.submit(task));
                }
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                go.countDown();
                for (Future<Integer> f : results) {
                    assertThat(f.get(30, TimeUnit.SECONDS)).isEqualTo(201);
                }
            } finally {
                pool.shutdownNow();
            }

            assertThat(count()).isEqualTo(2);
            assertThat(jdbc.queryForObject("select status from report_snapshots where version = 1", String.class))
                    .isEqualTo("SUPERSEDED");
            assertThat(jdbc.queryForObject("select status from report_snapshots where version = 2", String.class))
                    .isEqualTo("AWAITING_CONFIRMATIONS");
        }
    }

    @Test
    @DisplayName("닉네임이 바뀌어도 contentHash는 같고, 응답의 닉네임만 바뀐다(닉네임은 해시 입력이 아니다)")
    void 닉네임을_바꿔도_contentHash는_같다() throws Exception {
        JsonNode first = created(create(ROOM, BODY, key()));
        names.setName(ROOM, MATE_A, "바뀐별명");

        JsonNode second = created(create(ROOM, BODY, key()));

        assertThat(second.get("contentHash").asString()).isEqualTo(first.get("contentHash").asString());
        assertThat(member(first, MATE_A).get("nickname").asString()).isEqualTo("팀원일");
        assertThat(member(second, MATE_A).get("nickname").asString()).isEqualTo("바뀐별명");
    }

    // ---------------------------------------------------------------------------
    // 거절 경로
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("방장이 아니면 403이고 아무것도 저장되지 않는다")
    void 방장이_아니면_403() throws Exception {
        currentMember.signIn(ROOM, MATE_A, false);

        create(ROOM, BODY, key()).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));

        assertThat(count()).isZero();
    }

    @Test
    @DisplayName("방장이 아닌 사람이 잘못된 본문을 보내도 400이 아니라 403이다(권한 검사가 먼저)")
    void 비방장의_잘못된_본문은_403() throws Exception {
        currentMember.signIn(ROOM, MATE_A, false);

        create(ROOM, "{\"courseName\":\"\"}", key()).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Idempotency-Key 헤더가 없으면 400이고 아무것도 저장되지 않는다")
    void 멱등키가_없으면_400() throws Exception {
        mvc.perform(post("/api/v1/rooms/{roomId}/reports", ROOM).contentType("application/json").content(BODY))
                .andExpect(status().isBadRequest());

        assertThat(count()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"PLANNING", "SCHEDULING", "MEETING_SCHEDULED", "PROCESSING", "IN_PROGRESS", "REVIEW"})
    @DisplayName("과제 마무리 전 상태에서는 409 INVALID_STATE이고 아무것도 저장되지 않는다")
    void 마무리_전에는_409(String phase) throws Exception {
        rooms.setRoom(ROOM, "시험팀", phase, ZoneId.of("Asia/Seoul"));

        create(ROOM, BODY, key()).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INVALID_STATE"));

        assertThat(count()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"PLANNING", "MEETING_SCHEDULED", "IN_PROGRESS", "REVIEW"})
    @DisplayName("데모 방은 마무리 전 단계여도 201로 만들 수 있다(방 단계를 올리는 화면이 없어 시연 때 막히던 문제)")
    void 데모_방은_마무리_전에도_만들_수_있다(String phase) throws Exception {
        rooms.setRoom(ROOM, "시험팀", phase, ZoneId.of("Asia/Seoul"), true);

        create(ROOM, BODY, key()).andExpect(status().isCreated());

        assertThat(count()).isEqualTo(1);
    }

    @Test
    @DisplayName("마무리 전 상태에서 잘못된 본문을 보내면 400이 아니라 409다(상태 확인이 본문 검증보다 먼저)")
    void 상태_확인이_본문_검증보다_먼저() throws Exception {
        rooms.setRoom(ROOM, "시험팀", "IN_PROGRESS", ZoneId.of("Asia/Seoul"));

        create(ROOM, "{\"courseName\":\"\"}", key()).andExpect(status().isConflict());
    }

    @Test
    @DisplayName("periodStart가 periodEnd보다 늦으면 400 VALIDATION_ERROR이고 아무것도 저장되지 않는다")
    void 기간이_거꾸로면_400() throws Exception {
        String body = "{\"courseName\":\"소프트웨어공학\",\"periodStart\":\"2026-12-14\",\"periodEnd\":\"2026-12-01\"}";

        create(ROOM, body, key()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        assertThat(count()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"courseName\":\"\",\"periodStart\":\"2026-12-01\",\"periodEnd\":\"2026-12-14\"}",
            "{\"courseName\":\"   \",\"periodStart\":\"2026-12-01\",\"periodEnd\":\"2026-12-14\"}",
            "{\"periodStart\":\"2026-12-01\",\"periodEnd\":\"2026-12-14\"}",
            "{\"courseName\":\"소프트웨어공학\",\"periodEnd\":\"2026-12-14\"}",
            "{\"courseName\":\"소프트웨어공학\",\"periodStart\":\"12/01\",\"periodEnd\":\"2026-12-14\"}",
            "{\"courseName\":\"소프트웨어공학\",\"periodStart\":\"2026-12-01\",\"periodEnd\":\"2026-12-14\",\"extra\":1}",
            ""})
    @DisplayName("courseName이 비었거나 필수 필드가 없거나 형식이 틀리거나 정의되지 않은 필드가 있으면 400 VALIDATION_ERROR")
    void 본문이_틀리면_400(String body) throws Exception {
        create(ROOM, body, key()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        assertThat(count()).isZero();
    }

    // ---------------------------------------------------------------------------
    // 멱등
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("같은 Idempotency-Key와 같은 본문으로 다시 요청하면 같은 응답이고 리포트는 1개만 만들어진다")
    void 같은_키_재요청은_같은_응답과_1개() throws Exception {
        String key = key();
        JsonNode first = created(create(ROOM, BODY, key));

        JsonNode second = created(create(ROOM, BODY, key));

        assertThat(second).isEqualTo(first);
        assertThat(count()).isEqualTo(1);
    }

    @Test
    @DisplayName("같은 Idempotency-Key에 다른 본문이면 409 IDEMPOTENCY_KEY_REUSED이고 새로 저장되지 않는다")
    void 같은_키_다른_본문은_409() throws Exception {
        String key = key();
        created(create(ROOM, BODY, key));
        String other = "{\"courseName\":\"다른과목\",\"periodStart\":\"2026-12-01\",\"periodEnd\":\"2026-12-14\"}";

        create(ROOM, other, key).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));

        assertThat(count()).isEqualTo(1);
    }

    // ---------------------------------------------------------------------------
    // 회의 서비스(A)에 닿지 못할 때
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("회의 참석을 읽지 못하면(503) 생성이 실패하고 아무것도 저장되지 않으며 이전 버전도 그대로다")
    void 회의_포트가_503이면_저장하지_않는다() throws Exception {
        JsonNode first = created(create(ROOM, BODY, key()));
        attendance.makeUnavailable();

        create(ROOM, BODY, key()).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DEPENDENCY_UNAVAILABLE"));

        // 0/0을 조용히 채운 리포트도, 이전 버전을 SUPERSEDED로 바꾸는 부분 저장도 없어야 한다
        assertThat(count()).isEqualTo(1);
        assertThat(statusOf(first.get("id").asString())).isEqualTo("AWAITING_CONFIRMATIONS");
    }

    // ---------------------------------------------------------------------------
    // 도우미
    // ---------------------------------------------------------------------------

    private ResultActions create(long room, String body, String key) throws Exception {
        return mvc.perform(post("/api/v1/rooms/{roomId}/reports", room).header("Idempotency-Key", key)
                .contentType("application/json").content(body));
    }

    private JsonNode created(ResultActions result) throws Exception {
        return json.readTree(result.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
    }

    private static String key() {
        return "report-" + UUID.randomUUID();
    }

    private static JsonNode member(JsonNode report, long memberId) {
        for (JsonNode m : report.get("members")) {
            if (m.get("memberId").asString().equals(Long.toString(memberId))) {
                return m;
            }
        }
        throw new AssertionError("응답에 팀원 " + memberId + "이 없다");
    }

    private static List<String> ids(JsonNode member, String field) {
        List<String> result = new ArrayList<>();
        member.get(field).forEach(n -> result.add(n.asString()));
        return result;
    }

    // JSON 트리의 모든 키 이름(중첩 포함)
    private static List<String> keys(JsonNode node) {
        List<String> result = new ArrayList<>();
        if (node.isObject()) {
            for (String name : node.propertyNames()) {
                result.add(name);
                result.addAll(keys(node.get(name)));
            }
        } else if (node.isArray()) {
            node.forEach(n -> result.addAll(keys(n)));
        }
        return result;
    }

    private int count() {
        return jdbc.queryForObject("select count(*) from report_snapshots", Integer.class);
    }

    private String statusOf(String reportId) {
        return jdbc.queryForObject("select status from report_snapshots where id = ?", String.class,
                Long.parseLong(reportId));
    }

    private List<Long> requiredMemberIds(int version) throws Exception {
        String text = jdbc.queryForObject("select required_member_ids::text from report_snapshots where version = ?",
                String.class, version);
        List<Long> result = new ArrayList<>();
        json.readTree(text).forEach(n -> result.add(n.asLong()));
        return result;
    }

    // 제목으로 시드한 업무 ID를 문자열로 돌려준다
    private String taskId(String title) {
        return jdbc.queryForObject("select id::text from tasks where title = ?", String.class, title);
    }

    // 시나리오의 업무 두 개와 이력을 넣는다(기간 안: 서울 2026-12-02 ~ 12-06)
    private void seedTaskEvents() {
        long a = task("업무A", "2026-12-10T00:00:00Z");
        long b = task("업무B", "2026-12-12T00:00:00Z");
        event(a, OWNER, "ASSIGNED", "{\"assigneeMemberId\":" + MATE_A + ",\"dueAt\":\"2026-12-10T00:00:00Z\"}",
                "2026-12-02T01:00:00Z");
        event(a, MATE_A, "COMPLETED", "{}", "2026-12-05T01:00:00Z");
        event(b, OWNER, "ASSIGNED", "{\"assigneeMemberId\":" + MATE_B + ",\"dueAt\":\"2026-12-12T00:00:00Z\"}",
                "2026-12-02T02:00:00Z");
        event(b, OWNER, "HANDED_OVER", "{\"assigneeMemberId\":" + MATE_A + ",\"previousAssigneeMemberId\":" + MATE_B
                + ",\"dueAt\":\"2026-12-12T00:00:00Z\"}", "2026-12-06T02:00:00Z");
    }

    private long task(String title, String dueAt) {
        return jdbc.queryForObject("""
                insert into tasks (room_id, title, required_skills, estimated_minutes, due_at, status,
                                   source, is_active, version, created_at, updated_at)
                values (?, ?, '[]'::jsonb, 60, ?::timestamptz, 'TODO',
                        'MANUAL', true, 0, '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z')
                returning id
                """, Long.class, ROOM, title, dueAt);
    }

    private void event(long taskId, Long actor, String kind, String payloadJson, String occurredAt) {
        jdbc.update("""
                insert into task_events (task_id, actor_member_id, kind, payload, occurred_at, created_at, updated_at)
                values (?, ?, ?, ?::jsonb, ?::timestamptz, '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z')
                """, taskId, actor, kind, payloadJson, occurredAt);
    }
}
