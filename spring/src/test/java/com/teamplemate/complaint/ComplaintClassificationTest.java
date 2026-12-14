/*
 * 고충 분류 호출과 AI 서버 연결(이슈 #30 작업 4)의 수용 기준을 고정하는 통합 테스트.
 * 기준: task-4-brief, PRD F-13(5가지 분류, 심각한 내용은 상담 안내), CLAUDE.md 7절(원문 비노출, 이름 금지),
 *       추가 결정 (1) 이름 목록을 못 읽으면 저장하지 않고 RECEIVED로 둔다. 단, 심각한 고충은 이름 검사가
 *                     필요 없는 유형 기본 문장을 저장하므로 그대로 처리한다(상담 안내가 A 연결에 막히면 안 된다)
 *                 (2) 요약에 팀원 이름이 있거나 원문의 10자 이상을 그대로 옮기면 유형 기본 문장으로 바꾼다.
 *
 * 두 부분으로 나뉜다.
 *   - 서비스: AI는 FakeComplaintClassifierPort, 팀원 이름은 FakeMemberNamePort로 바꾼다.
 *   - HTTP 어댑터: 컨텍스트에서 구체 클래스를 꺼내 이 PC 안의 스텁 서버(JDK HttpServer)에 붙인다.
 * 네트워크 밖으로는 나가지 않는다. 본문과 이름은 모두 시험용 가짜 값이다(CLAUDE.md 2절).
 */
package com.teamplemate.complaint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.complaint.entity.ComplaintCategory;
import com.teamplemate.complaint.port.ComplaintClassifierPort.Classification;
import com.teamplemate.complaint.port.FakeComplaintClassifierPort;
import com.teamplemate.complaint.port.FakeMemberNamePort;
import com.teamplemate.complaint.port.HttpComplaintClassifierAdapter;
import com.teamplemate.complaint.port.UnavailableMemberNameAdapter;
import com.teamplemate.complaint.service.ComplaintClassificationService;
import com.teamplemate.complaint.service.ComplaintIntakeService;
import com.teamplemate.conversation.port.FakePushPort;
import com.teamplemate.shared.ai.AiServerProperties;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.FakeRoomClockPort;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
@ExtendWith(OutputCaptureExtension.class)
class ComplaintClassificationTest {

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    private static final long ME = 10L;
    private static final long MATE = 11L;

    // 시험용 원문. 로그, 요약, 팀 쪽 어디에도 나타나면 안 된다
    private static final String RAW = "시험용 원문 secret-raw-complaint-4c1d 입니다";
    private static final String RAW_MARKER = "secret-raw-complaint-4c1d";
    private static final String COUNSEL_REPLY =
            "이 내용은 팀에 올리지 않을게요. 담당 교수님이나 학과 상담실에 먼저 이야기해 주세요.";
    private static final String ATTENDANCE_DEFAULT = "회의 지각·불참에 대한 고충";
    private static final String FULL_NAME = "시험팀원가";
    private static final String NICKNAME = "테스트별명";

    private static final String TOKEN = "test-service-token-only";
    private static final String CLASSIFY_PATH = "/internal/v1/complaint-classifications";
    private static final String OK_BODY = "{\"category\":\"ATTENDANCE\",\"summary\":\"회의 참석에 대한 고충\","
            + "\"serious\":false,\"modelId\":\"test-model\",\"promptVersion\":\"classify.v1\"}";

    // AI 서버 대신 요청을 받아 적고 정해 둔 응답을 돌려주는 스텁. 컨텍스트가 주소를 읽기 전에 떠 있어야 한다
    private static final HttpServer AI_STUB = startStub();
    private static final List<Received> RECEIVED_REQUESTS = new ArrayList<>();
    private static volatile int stubStatus = 200;
    private static volatile String stubBody = OK_BODY;

    private record Received(String method, String path, String authorization, String contentType, String body) {}

    // brief가 정한 환경변수 이름으로 넣는다. application.properties가 어떤 설정 키로 받든 상관없다
    @DynamicPropertySource
    static void aiServer(DynamicPropertyRegistry registry) {
        registry.add("AI_BASE_URL", () -> "http://127.0.0.1:" + AI_STUB.getAddress().getPort());
        registry.add("SPRING_SERVICE_TOKEN", () -> TOKEN);
    }

    private final JsonMapper json = new JsonMapper();
    private final ApplicationContext context;
    private final JdbcTemplate jdbc;
    private final ComplaintClassificationService service;
    private final ComplaintIntakeService intake;
    private final FakeComplaintClassifierPort classifier;
    private final FakeMemberNamePort memberNames;
    private final FakeRoomClockPort clock;
    private final FakePushPort push;

    @Autowired
    ComplaintClassificationTest(ApplicationContext context, JdbcTemplate jdbc,
            ComplaintClassificationService service, ComplaintIntakeService intake,
            FakeComplaintClassifierPort classifier, FakeMemberNamePort memberNames, FakeRoomClockPort clock,
            FakePushPort push) {
        this.context = context;
        this.jdbc = jdbc;
        this.service = service;
        this.intake = intake;
        this.classifier = classifier;
        this.memberNames = memberNames;
        this.clock = clock;
        this.push = push;
    }

    @BeforeEach
    void reset() {
        jdbc.execute("truncate table proposal_approvals, proposal_reviews, complaints, rule_proposals, followups, "
                + "messages, agent_steps, agent_runs restart identity cascade");
        classifier.clear();
        memberNames.clear();
        clock.clear();
        push.clear();
        for (long roomId : new long[] {ROOM, OTHER_ROOM}) {
            clock.setRoomNow(roomId, Instant.parse("2026-12-14T12:00:00Z"));
            clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
        }
        memberNames.setNames(ROOM, List.of(FULL_NAME, NICKNAME));
        RECEIVED_REQUESTS.clear();
        stubStatus = 200;
        stubBody = OK_BODY;
    }

    // 저장 실패를 만들려고 건 임시 제약은 다른 테스트에 남지 않게 지운다
    @AfterEach
    void dropTestConstraint() {
        jdbc.execute("alter table messages drop constraint if exists ck_test_counsel_reply");
    }

    @AfterAll
    static void stopStub() {
        AI_STUB.stop(0);
    }

    // ---------------------------------------------------------------------------
    // 분류 저장
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("접수한 고충을 분류해 유형과 요약을 저장하고, 상태는 RECEIVED로 두며, 분류한 건수를 돌려준다")
    void classificationIsStored() {
        long id = receive(ROOM, ME, RAW);
        classifier.answer(id, ComplaintCategory.WORKLOAD, "업무가 한쪽에 몰린다는 고충", false);

        assertThat(service.classifyPending(ROOM)).isEqualTo(1);

        assertThat(complaint(id)).containsEntry("category", "WORKLOAD")
                .containsEntry("summary", "업무가 한쪽에 몰린다는 고충")
                .containsEntry("status", "RECEIVED");
        assertThat(classifier.calls()).extracting(FakeComplaintClassifierPort.Call::roomId,
                        FakeComplaintClassifierPort.Call::complaintId, FakeComplaintClassifierPort.Call::text)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(ROOM, id, RAW));
        // 심각하지 않으면 분류만 한다. 답장, 규칙 제안, 에이전트 실행, 알림은 없다
        assertThat(count("messages where kind = 'PRIVATE_REPLY' and body = '" + COUNSEL_REPLY + "'")).isZero();
        assertThat(count("messages where visibility = 'TEAM'")).isZero();
        assertThat(count("rule_proposals")).isZero();
        assertThat(count("agent_runs")).isZero();
        assertThat(push.memberCalls()).isEmpty();
        assertThat(push.teamCalls()).isEmpty();
    }

    @Test
    @DisplayName("AI 호출은 DB 트랜잭션 밖에서 한다")
    void classifierCalledOutsideTransaction() {
        receive(ROOM, ME, RAW);

        service.classifyPending(ROOM);

        assertThat(classifier.calls()).singleElement()
                .extracting(FakeComplaintClassifierPort.Call::inTransaction).isEqualTo(false);
    }

    @Test
    @DisplayName("이 방의 분류 전 고충만 대상이다. 다른 방, 이미 분류한 고충은 다시 부르지 않는다")
    void onlyUnclassifiedOfThisRoom() {
        long mine = receive(ROOM, ME, RAW);
        long otherRoom = receive(OTHER_ROOM, ME, RAW);

        assertThat(service.classifyPending(ROOM)).isEqualTo(1);
        assertThat(service.classifyPending(ROOM)).isZero();

        assertThat(classifier.calls()).extracting(FakeComplaintClassifierPort.Call::complaintId)
                .containsExactly(mine);
        assertThat(complaint(otherRoom)).containsEntry("category", null).containsEntry("summary", null);
    }

    // ---------------------------------------------------------------------------
    // 심각한 내용
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("심각한 내용이면 RESOLVED로 끝내고 본인에게만 상담 안내 1:1 답장을 보내며 팀 메시지는 0건이다")
    void seriousComplaintIsResolvedWithPrivateReply() {
        long id = receive(ROOM, ME, RAW);
        classifier.answer(id, ComplaintCategory.UNVERIFIABLE, "상담이 필요한 고충", true);

        assertThat(service.classifyPending(ROOM)).isEqualTo(1);

        assertThat(complaint(id)).containsEntry("status", "RESOLVED").containsEntry("rule_proposal_id", null)
                .containsEntry("category", "UNVERIFIABLE");
        // 심각한 고충은 AI 요약 대신 유형 기본 문장을 저장한다
        assertThat((String) complaint(id).get("summary")).isNotBlank().isNotEqualTo("상담이 필요한 고충");
        List<Map<String, Object>> replies =
                jdbc.queryForList("select * from messages where body = ?", COUNSEL_REPLY);
        assertThat(replies).singleElement().satisfies(reply -> {
            assertThat(reply).containsEntry("room_id", ROOM)
                    .containsEntry("visibility", "PRIVATE")
                    .containsEntry("private_member_id", ME)
                    .containsEntry("kind", "PRIVATE_REPLY")
                    .containsEntry("sender_member_id", null);
            assertThat(reply.get("sender_kind")).isNotEqualTo("MEMBER");
        });
        assertThat(push.memberCalls()).containsExactly(new FakePushPort.MemberCall(ROOM, ME));
        assertThat(push.teamCalls()).isEmpty();
        assertThat(count("messages where visibility = 'TEAM'")).isZero();
        assertThat(count("rule_proposals")).isZero();
        assertThat(count("agent_runs")).isZero();

        // 끝난 고충은 다음 배치에서 다시 처리하지 않는다
        assertThat(service.classifyPending(ROOM)).isZero();
        assertThat(count("messages where body = '" + COUNSEL_REPLY + "'")).isEqualTo(1);
    }

    @Test
    @DisplayName("상담 안내 답장 저장이 실패하면 그 고충은 RECEIVED로 남고, 다음 건은 계속 처리하며, 로그에 원문이 없다")
    void replyFailureRollsBackAndContinues(CapturedOutput output) {
        long serious = receive(ROOM, ME, RAW);
        long normal = receive(ROOM, MATE, RAW);
        classifier.answer(serious, ComplaintCategory.UNVERIFIABLE, "상담이 필요한 고충", true);
        jdbc.execute("alter table messages add constraint ck_test_counsel_reply "
                + "check (position('이 내용은 팀에 올리지 않을게요' in body) = 0)");

        assertThat(service.classifyPending(ROOM)).isEqualTo(1);

        assertThat(complaint(serious)).containsEntry("status", "RECEIVED").containsEntry("category", null);
        assertThat(complaint(normal)).containsEntry("category", "DELAY");
        assertThat(output.getAll()).doesNotContain(RAW_MARKER);
    }

    // ---------------------------------------------------------------------------
    // 요약 교체
    // ---------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {FULL_NAME + "가 회의에 늦는다는 고충", "회의에 늦는 " + NICKNAME + "에 대한 고충"})
    @DisplayName("요약에 팀원 이름이나 닉네임이 있으면 유형 기본 문장으로 바꿔 저장한다")
    void summaryWithMemberNameIsReplaced(String summary) {
        long id = receive(ROOM, ME, RAW);
        classifier.answer(id, ComplaintCategory.ATTENDANCE, summary, false);

        assertThat(service.classifyPending(ROOM)).isEqualTo(1);

        assertThat(complaint(id)).containsEntry("category", "ATTENDANCE")
                .containsEntry("summary", ATTENDANCE_DEFAULT);
        assertThat(memberNames.calls()).contains(ROOM).containsOnly(ROOM);
    }

    // 다른 유형의 기본 문장은 문서에 없어 문구를 고정하지 않는다
    @ParameterizedTest
    @ValueSource(strings = {"ATTENDANCE", "DELAY", "WORKLOAD", "NO_RESPONSE", "UNVERIFIABLE"})
    @DisplayName("어느 유형이든 이름이 섞인 요약은 이름이 없는 다른 문장으로 바뀐다")
    void everyCategoryHasDefaultSentence(String category) {
        long id = receive(ROOM, ME, RAW);
        classifier.answer(id, ComplaintCategory.valueOf(category), FULL_NAME + "에 대한 고충", false);

        service.classifyPending(ROOM);

        assertThat((String) complaint(id).get("summary")).isNotBlank()
                .doesNotContain(FULL_NAME)
                .doesNotContain(NICKNAME);
    }

    @Test
    @DisplayName("요약이 원문 전체이거나 원문 속 10자를 그대로 옮긴 것이면 유형 기본 문장으로 바꾼다")
    void summaryCopiedFromRawIsReplaced() {
        String raw = "가나다라마바사아자차카타파하 시험 문장";
        long whole = receive(ROOM, ME, raw);
        long exactlyTen = receive(ROOM, MATE, raw);
        classifier.answer(whole, ComplaintCategory.ATTENDANCE, raw, false);
        classifier.answer(exactlyTen, ComplaintCategory.ATTENDANCE, "다라마바사아자차카타", false);

        service.classifyPending(ROOM);

        assertThat(complaint(whole)).containsEntry("summary", ATTENDANCE_DEFAULT);
        assertThat(complaint(exactlyTen)).containsEntry("summary", ATTENDANCE_DEFAULT);
    }

    @Test
    @DisplayName("원문과 9자만 겹치거나 원문에 없는 요약은 그대로 저장한다")
    void shortOverlapIsKept() {
        String raw = "가나다라마바사아자차카타파하 시험 문장";
        long nine = receive(ROOM, ME, raw);
        long own = receive(ROOM, MATE, raw);
        classifier.answer(nine, ComplaintCategory.ATTENDANCE, "다라마바사아자차카", false);
        classifier.answer(own, ComplaintCategory.ATTENDANCE, "회의 참석이 고르지 않다는 고충", false);

        service.classifyPending(ROOM);

        assertThat(complaint(nine)).containsEntry("summary", "다라마바사아자차카");
        assertThat(complaint(own)).containsEntry("summary", "회의 참석이 고르지 않다는 고충");
    }

    @Test
    @DisplayName("10자 미만의 짧은 원문도 요약에 통째로 들어 있으면(공백·줄바꿈 차이 무시) 유형 기본 문장으로 바꾼다")
    void shortRawContainedInSummaryIsReplaced() {
        long id = receive(ROOM, ME, "가짜  짧은\n원문");
        classifier.answer(id, ComplaintCategory.ATTENDANCE, "가짜 짧은 원문이라는 고충", false);

        service.classifyPending(ROOM);

        assertThat(complaint(id)).containsEntry("summary", ATTENDANCE_DEFAULT);
    }

    // ---------------------------------------------------------------------------
    // 이름 목록을 못 읽는 경우
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("이름 목록을 못 읽으면 분류를 저장하지 않고 답장 없이 RECEIVED로 두며, 다음 배치에서 다시 분류한다")
    void unavailableNamesKeepReceived(CapturedOutput output) {
        long normal = receive(ROOM, ME, RAW);
        memberNames.makeUnavailable();
        long messages = count("messages");

        assertThat(service.classifyPending(ROOM)).isZero();

        assertThat(complaint(normal)).containsEntry("status", "RECEIVED")
                .containsEntry("category", null)
                .containsEntry("summary", null);
        assertThat(count("messages")).isEqualTo(messages);
        assertThat(push.memberCalls()).isEmpty();
        assertThat(output.getAll()).doesNotContain(RAW_MARKER);

        memberNames.clear();
        assertThat(service.classifyPending(ROOM)).isEqualTo(1);
    }

    @Test
    @DisplayName("심각한 고충은 이름 목록을 못 읽어도 RESOLVED로 끝내고 상담 안내를 보내며, 유형 기본 문장을 저장한다")
    void seriousComplaintIgnoresUnavailableNames() {
        long serious = receive(ROOM, MATE, RAW);
        classifier.answer(serious, ComplaintCategory.ATTENDANCE, "상담이 필요한 고충", true);
        memberNames.makeUnavailable();

        assertThat(service.classifyPending(ROOM)).isEqualTo(1);

        assertThat(complaint(serious)).containsEntry("status", "RESOLVED")
                .containsEntry("category", "ATTENDANCE")
                .containsEntry("summary", ATTENDANCE_DEFAULT);
        assertThat(count("messages where body = '" + COUNSEL_REPLY + "'")).isEqualTo(1);
        assertThat(push.memberCalls()).containsExactly(new FakePushPort.MemberCall(ROOM, MATE));
        assertThat(push.teamCalls()).isEmpty();
    }

    @Test
    @DisplayName("A 연동 전 임시 어댑터는 이름 조회를 503으로 거절한다")
    void memberNamesUnavailableBeforeIntegration() {
        UnavailableMemberNameAdapter adapter = context.getBean(UnavailableMemberNameAdapter.class);

        assertThatThrownBy(() -> adapter.findAllNames(ROOM))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
    }

    // ---------------------------------------------------------------------------
    // 한 건 실패, 로그
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("한 건의 분류가 실패해도 나머지는 처리하고, 실패한 건은 RECEIVED로 남아 다음에 다시 분류한다")
    void oneFailureDoesNotStopOthers() {
        long first = receive(ROOM, ME, RAW);
        long failing = receive(ROOM, MATE, RAW);
        long unexpected = receive(ROOM, ME, RAW);
        long last = receive(ROOM, MATE, RAW);
        classifier.fail(failing, new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE));
        classifier.fail(unexpected, new IllegalStateException("예상하지 못한 시험용 오류"));

        assertThat(service.classifyPending(ROOM)).isEqualTo(2);

        assertThat(complaint(first)).containsEntry("category", "DELAY");
        assertThat(complaint(last)).containsEntry("category", "DELAY");
        for (long id : new long[] {failing, unexpected}) {
            assertThat(complaint(id)).containsEntry("status", "RECEIVED").containsEntry("category", null);
        }

        classifier.recover();
        assertThat(service.classifyPending(ROOM)).isEqualTo(2);
    }

    @Test
    @DisplayName("분류 성공, 심각 처리, 실패(예외 메시지에 원문이 섞여도) 어느 경우에도 로그에 원문이 남지 않는다")
    void rawTextNeverLogged(CapturedOutput output) {
        receive(ROOM, ME, RAW);
        long serious = receive(ROOM, ME, RAW);
        long failing = receive(ROOM, MATE, RAW);
        classifier.answer(serious, ComplaintCategory.UNVERIFIABLE, "상담이 필요한 고충", true);
        classifier.fail(failing, new IllegalStateException("응답 본문 " + RAW));

        assertThat(service.classifyPending(ROOM)).isEqualTo(2);

        assertThat(output.getAll()).doesNotContain(RAW_MARKER);
    }

    // ---------------------------------------------------------------------------
    // HTTP 어댑터와 설정
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("spring.web DEBUG 로그를 켜도 원문과 AI 요약이 로그에 남지 않는다")
    void debugLogHidesRawAndSummary(CapturedOutput output) {
        HttpComplaintClassifierAdapter adapter = context.getBean(HttpComplaintClassifierAdapter.class);
        // RestClient는 DEBUG에서 주고받는 객체의 toString()을 찍는다. 운영 중 로그 레벨을 올려도 안전해야 한다
        String summaryMarker = "secret-summary-7a3f";
        stubBody = OK_BODY.replace("회의 참석에 대한 고충", summaryMarker);
        LoggingSystem logging = LoggingSystem.get(getClass().getClassLoader());
        logging.setLogLevel("org.springframework.web", LogLevel.DEBUG);
        try {
            assertThat(adapter.classify(ROOM, 5L, RAW).summary()).isEqualTo(summaryMarker);
        } finally {
            // null: 설정 파일의 값으로 되돌린다
            logging.setLogLevel("org.springframework.web", null);
        }

        // 디버그 로그가 실제로 켜졌는지 먼저 확인한다. 꺼져 있으면 아래 검사는 아무것도 확인하지 못한다
        assertThat(output.getAll()).contains("DefaultRestClient");
        assertThat(output.getAll()).doesNotContain(RAW_MARKER).doesNotContain(summaryMarker);
    }

    @Test
    @DisplayName("어댑터는 분류 API에 서비스 토큰과 문자열 ID의 JSON을 POST하고 200 응답을 Classification으로 읽는다")
    void adapterSendsContractRequest() {
        HttpComplaintClassifierAdapter adapter = context.getBean(HttpComplaintClassifierAdapter.class);

        Classification result = adapter.classify(ROOM, 5L, RAW);

        assertThat(result).isEqualTo(new Classification(ComplaintCategory.ATTENDANCE, "회의 참석에 대한 고충", false));
        assertThat(RECEIVED_REQUESTS).singleElement().satisfies(request -> {
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.path()).isEqualTo(CLASSIFY_PATH);
            assertThat(request.authorization()).isEqualTo("Bearer " + TOKEN);
            assertThat(request.contentType()).startsWith("application/json");
            // AI 쪽 ClassificationRequest는 extra="forbid"라 다른 필드가 있으면 거절한다. ID는 문자열이다
            @SuppressWarnings("unchecked")
            Map<String, Object> body = json.readValue(request.body(), Map.class);
            assertThat(body).containsOnly(Map.entry("roomId", "1"), Map.entry("complaintId", "5"),
                    Map.entry("text", RAW));
        });
    }

    @ParameterizedTest
    @ValueSource(ints = {202, 401, 422, 500, 503})
    @DisplayName("200이 아닌 응답은 본문이 분류 모양이어도 DEPENDENCY_UNAVAILABLE이고, 예외와 로그에 원문이 없다")
    void nonOkResponseIsFailure(int status, CapturedOutput output) {
        HttpComplaintClassifierAdapter adapter = context.getBean(HttpComplaintClassifierAdapter.class);
        stubStatus = status;
        // 오류 응답이 원문을 되돌려 주는 최악의 경우
        stubBody = status == 202 ? OK_BODY : "{\"code\":\"X\",\"message\":\"" + RAW + "\"}";

        assertThatThrownBy(() -> adapter.classify(ROOM, 5L, RAW))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE);
                    assertThat(e.getMessage()).doesNotContain(RAW_MARKER);
                });
        assertThat(RECEIVED_REQUESTS).hasSize(1);
        assertThat(output.getAll()).doesNotContain(RAW_MARKER);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "",
        "{}",
        "not-json",
        "{\"category\":\"OTHER\",\"summary\":\"고충\",\"serious\":false}",
        "{\"category\":\"DELAY\",\"serious\":false}",
        "{\"category\":\"DELAY\",\"summary\":\"  \",\"serious\":false}",
        "{\"category\":\"DELAY\",\"summary\":\"고충\"}"
    })
    @DisplayName("200이어도 유형·요약·심각 여부가 온전하지 않으면 DEPENDENCY_UNAVAILABLE이다")
    void malformedResponseIsFailure(String body) {
        HttpComplaintClassifierAdapter adapter = context.getBean(HttpComplaintClassifierAdapter.class);
        stubBody = body;

        assertThatThrownBy(() -> adapter.classify(ROOM, 5L, RAW))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
    }

    @Test
    @DisplayName("AI 서버 설정은 AI_BASE_URL과 SPRING_SERVICE_TOKEN에서 읽고, 문자열로 바꿔도 토큰이 보이지 않는다")
    void aiServerPropertiesHideToken() {
        AiServerProperties properties = context.getBean(AiServerProperties.class);

        assertThat(properties.baseUrl()).isEqualTo("http://127.0.0.1:" + AI_STUB.getAddress().getPort());
        assertThat(properties.serviceToken()).isEqualTo(TOKEN);
        assertThat(properties.toString()).doesNotContain(TOKEN);
    }

    @Test
    @DisplayName("spring의 환경변수 예시에 AI_BASE_URL과 SPRING_SERVICE_TOKEN이 있다")
    void environmentExampleListsAiSettings() throws IOException {
        // Gradle 테스트의 작업 디렉터리는 spring/ 이다
        String example = Files.readString(Path.of(".env.example"));

        assertThat(example).contains("AI_BASE_URL").contains("SPRING_SERVICE_TOKEN");
    }

    // ---------------------------------------------------------------------------
    // 도우미
    // ---------------------------------------------------------------------------

    // 실제 접수 서비스로 RECEIVED 고충을 만들고 ID를 돌려준다. 접수 확인의 알림 기록은 지운다
    private long receive(long roomId, long memberId, String text) {
        intake.receive(roomId, memberId, text, null);
        push.clear();
        return jdbc.queryForObject("select max(id) from complaints", Long.class);
    }

    private Map<String, Object> complaint(long id) {
        return jdbc.queryForMap("select * from complaints where id = ?", id);
    }

    private long count(String fromAndWhere) {
        return jdbc.queryForObject("select count(*) from " + fromAndWhere, Long.class);
    }

    private static HttpServer startStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
            server.createContext("/", exchange -> {
                RECEIVED_REQUESTS.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        exchange.getRequestHeaders().getFirst("Authorization"),
                        exchange.getRequestHeaders().getFirst("Content-Type"),
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                byte[] body = stubBody.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                // 길이 0을 그대로 주면 chunked가 되므로, 빈 본문은 -1(본문 없음)로 보낸다
                exchange.sendResponseHeaders(stubStatus, body.length == 0 ? -1 : body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
