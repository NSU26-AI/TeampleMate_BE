/*
 * A082 기여 집계본 조회, A083 본인 설명 수정, A084 본인 확인의 수용 기준을 고정하는 통합 테스트(이슈 #68 Task 5).
 *   GET /api/v1/rooms/{roomId}/reports/{reportId}                    200 Report  (MEMBER, LEFT는 본인이 대상일 때만)
 *   PUT /api/v1/rooms/{roomId}/reports/{reportId}/my-explanation     200 Report  (REPORT_SUBJECT, 본문 ReportExplanation)
 *   PUT /api/v1/rooms/{roomId}/reports/{reportId}/my-confirmation    200 Report  (REPORT_SUBJECT, 본문 ReportConfirm)
 * 기준: API 명세 A082~A084와 접근 제어 REPORT_SUBJECT("해당 스냅샷의 본인 항목 확인 대상. LEFT 멤버는 해당 리포트와
 *       본인 근거에 한정"), openapi ReportExplanation·ReportConfirm·Report·ReportMember(additionalProperties=false),
 *       PRD F-16(전원 확인 후에만 PDF, 점수·순위·발언량·고충·팀원 비교 금지), 오류 코드표(VERSION_CONFLICT, INVALID_STATE).
 *
 * 준비 방식(ReportCreateApiTest 선례): 방·팀원·참석·닉네임은 Fake 포트, 스냅샷은 A081 POST로 만든다. 다른 팀원의 확인·설명처럼
 * "이미 있는 상태"는 API가 아니라 SQL로 직접 넣는다(이 테스트가 검증하려는 기능과 준비가 섞이지 않게 하려는 것이다).
 * 요청자는 Fake로 바꾼다:
 *   - ACTIVE 팀원      : CurrentMemberPort 에 로그인 + ReportRoomPort.subjectMemberId 에 같은 ID
 *   - 탈퇴(LEFT) 팀원  : CurrentMemberPort 는 FORBIDDEN(구성원 아님), ReportRoomPort.subjectMemberId 에만 ID가 남는다
 *   - 방과 무관한 사람 : 둘 다 비어 있다
 *
 * 시나리오: 방 1, 팀원 10(방장)·11·12, 모두 확인 대상. 방 2는 "다른 방" 거절 검증용이다. 이름은 모두 가짜 값이다.
 *
 * 이 테스트가 굳히지 않는 것(문서가 정하지 않아 보고서에 올렸다): READY 상태에서의 설명 수정, 대상이 아닌 LEFT 사용자의 PUT 응답 코드.
 */
package com.teamplemate.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.conversation.port.FakeMemberDisplayNamePort;
import com.teamplemate.report.port.FakeMeetingAttendancePort;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeReportRoomPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
class ReportConfirmApiTest {

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    private static final long OWNER = 10L;
    private static final long MATE_A = 11L;
    private static final long MATE_B = 12L;
    // 확인 대상이 아닌 사람(리포트를 만든 뒤에 들어온 팀원, 또는 다른 방 사람)
    private static final long OUTSIDER = 99L;
    private static final Instant NOW = Instant.parse("2026-12-14T12:00:00Z");
    private static final String BODY = """
            {"courseName":"소프트웨어공학","periodStart":"2026-12-01","periodEnd":"2026-12-14"}""";
    private static final String WRONG_HASH = "0".repeat(64);

    private final JsonMapper json = new JsonMapper();
    private final MockMvc mvc;
    private final JdbcTemplate jdbc;
    private final FakeCurrentMemberPort currentMember;
    private final FakeReportRoomPort rooms;
    private final FakeMeetingAttendancePort attendance;
    private final FakeMemberDisplayNamePort names;
    private final FakeRoomClockPort clock;

    @Autowired
    ReportConfirmApiTest(WebApplicationContext context, JdbcTemplate jdbc, FakeCurrentMemberPort currentMember,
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
        currentMember.clearThread();
        rooms.clear();
        rooms.clearThread();
        attendance.clear();
        names.clear();
        clock.clear();

        for (long room : List.of(ROOM, OTHER_ROOM)) {
            rooms.setRoom(room, "시험팀" + room, "WRAP_UP", ZoneId.of("Asia/Seoul"));
            clock.setRoomNow(room, NOW);
            clock.setRoomZone(room, ZoneId.of("Asia/Seoul"));
            attendance.setAttendance(room, List.of());
        }
        rooms.setActiveMembers(ROOM, List.of(OWNER, MATE_A, MATE_B));
        rooms.setActiveMembers(OTHER_ROOM, List.of(20L, 21L));
        names.setName(ROOM, OWNER, "방장별명");
        names.setName(ROOM, MATE_A, "팀원일");
        names.setName(ROOM, MATE_B, "팀원이");
        names.setName(OTHER_ROOM, 20L, "다른방장");
        names.setName(OTHER_ROOM, 21L, "다른팀원");
    }

    // ---------------------------------------------------------------------------
    // A082 조회
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("ACTIVE 팀원은 조회할 수 있다: 200 Report, 팀원 3명, 만든 직후라 AWAITING_CONFIRMATIONS이고 확인한 사람이 없다")
    void ACTIVE_팀원은_조회할_수_있다() throws Exception {
        JsonNode created = createReport();
        asActive(MATE_A);

        JsonNode report = ok(getReport(ROOM, id(created)));

        assertThat(report.get("id").asString()).isEqualTo(id(created));
        assertThat(report.get("contentHash").asString()).isEqualTo(hash(created));
        assertThat(report.get("status").asString()).isEqualTo("AWAITING_CONFIRMATIONS");
        assertThat(report.get("members")).hasSize(3);
        for (JsonNode m : report.get("members")) {
            assertThat(m.get("confirmed").asBoolean()).isFalse();
        }
    }

    @Test
    @DisplayName("다른 방에 있는 reportId를 URL의 방으로 부르면 404이고 내용은 새지 않는다(roomId와 room_id 일치)")
    void 다른_방의_reportId는_404() throws Exception {
        currentMember.signIn(OTHER_ROOM, 20L, true);
        JsonNode other = created(post("/api/v1/rooms/{r}/reports", OTHER_ROOM).header("Idempotency-Key", key())
                .contentType("application/json").content(BODY));
        asActive(MATE_A);

        getReport(ROOM, id(other)).andExpect(status().isNotFound());
        // 설명·확인도 같은 이유로 404이고 어떤 행도 만들지 않는다
        assertThat(count()).isEqualTo(1);
        putExplanation(ROOM, id(other), hash(other), "남의 방 설명").andExpect(status().isNotFound());
        putConfirmation(ROOM, id(other), hash(other)).andExpect(status().isNotFound());
        assertThat(confirmationCount()).isZero();
    }

    @Test
    @DisplayName("없는 reportId는 404이다")
    void 없는_reportId는_404() throws Exception {
        createReport();
        asActive(MATE_A);

        getReport(ROOM, "999999").andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("방 구성원이 아니면(ACTIVE도 확인 대상도 아님) 403이다")
    void 구성원이_아니면_403() throws Exception {
        JsonNode created = createReport();
        // 로그인 정보와 팀원 ID 모두 이 방에 없다
        currentMember.clear();

        getReport(ROOM, id(created)).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    @DisplayName("탈퇴(LEFT)한 확인 대상은 본인 보고서를 열람하고 설명하고 확인할 수 있다")
    void 탈퇴한_확인_대상은_열람_설명_확인이_가능하다() throws Exception {
        JsonNode created = createReport();
        // 리포트를 만든 뒤 팀원 12가 나갔다: 활성 목록에서 빠지고 CurrentMemberPort 에서도 구성원이 아니다
        rooms.setActiveMembers(ROOM, List.of(OWNER, MATE_A));
        asLeft(MATE_B);

        ok(getReport(ROOM, id(created)));
        JsonNode explained = ok(putExplanation(ROOM, id(created), hash(created), "나가기 전 설명"));
        assertThat(member(explained, MATE_B).get("explanation").asString()).isEqualTo("나가기 전 설명");
        JsonNode confirmed = ok(putConfirmation(ROOM, id(created), hash(created)));
        assertThat(member(confirmed, MATE_B).get("confirmed").asBoolean()).isTrue();
        assertThat(confirmedAt(id(created), MATE_B)).isNotNull();
    }

    @Test
    @DisplayName("확인 대상이 아닌 LEFT 사용자는 조회가 404이다(존재 자체를 숨긴다)")
    void 대상_아닌_LEFT_사용자는_404() throws Exception {
        JsonNode created = createReport();
        // 이 방의 팀원이었던 적은 있으나(subjectMemberId 있음) 이 리포트의 확인 대상은 아니다
        asLeft(OUTSIDER);

        getReport(ROOM, id(created)).andExpect(status().isNotFound());
    }

    // ---------------------------------------------------------------------------
    // A083 설명 수정
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("설명을 저장하면 200이고 응답과 report_confirmations에 본인 설명이 들어가며 확인 상태는 아니다")
    void 설명을_저장한다() throws Exception {
        JsonNode created = createReport();
        asActive(MATE_A);

        JsonNode report = ok(putExplanation(ROOM, id(created), hash(created), "리뷰 때문에 늦었습니다"));

        assertThat(member(report, MATE_A).get("explanation").asString()).isEqualTo("리뷰 때문에 늦었습니다");
        assertThat(member(report, MATE_A).get("confirmed").asBoolean()).isFalse();
        assertThat(explanationOf(id(created), MATE_A)).isEqualTo("리뷰 때문에 늦었습니다");
        assertThat(report.get("status").asString()).isEqualTo("AWAITING_CONFIRMATIONS");
        // 다른 팀원 항목에는 설명이 없다
        assertThat(member(report, MATE_B).get("explanation").isNull()).isTrue();
    }

    @Test
    @DisplayName("설명은 500자까지 허용하고 501자는 400 VALIDATION_ERROR이며 저장하지 않는다")
    void 설명은_500자까지() throws Exception {
        JsonNode created = createReport();
        asActive(MATE_A);

        ok(putExplanation(ROOM, id(created), hash(created), "가".repeat(500)));
        assertThat(explanationOf(id(created), MATE_A)).hasSize(500);

        putExplanation(ROOM, id(created), hash(created), "나".repeat(501)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        // 거절한 요청은 앞의 저장을 건드리지 않는다
        assertThat(explanationOf(id(created), MATE_A)).isEqualTo("가".repeat(500));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"explanation\":\"설명만\"}",
            "{\"contentHash\":\"HASH\"}",
            "{\"contentHash\":\"HASH\",\"explanation\":null}",
            "{\"contentHash\":\"HASH\",\"explanation\":\"설명\",\"extra\":1}",
            ""})
    @DisplayName("설명 본문에 필수 필드가 없거나 null이거나 정의되지 않은 필드가 있으면 400 VALIDATION_ERROR이고 저장하지 않는다")
    void 설명_본문이_틀리면_400(String template) throws Exception {
        JsonNode created = createReport();
        asActive(MATE_A);

        mvc.perform(put(url(ROOM, id(created)) + "/my-explanation").contentType("application/json")
                .content(template.replace("HASH", hash(created)))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        assertThat(confirmationCount()).isZero();
    }

    @Test
    @DisplayName("설명의 contentHash가 스냅샷과 다르면 409 VERSION_CONFLICT이고 저장하지 않는다")
    void 설명_해시가_다르면_409() throws Exception {
        JsonNode created = createReport();
        asActive(MATE_A);

        putExplanation(ROOM, id(created), WRONG_HASH, "옛 화면 기준 설명").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));

        assertThat(confirmationCount()).isZero();
    }

    @Test
    @DisplayName("설명을 고치면 본인 확인이 취소되어 confirmed가 false로 돌아가고, 응답 status는 여전히 확인 대기이다")
    void 설명을_고치면_본인_확인이_취소된다() throws Exception {
        JsonNode created = createReport();
        seedConfirmation(id(created), MATE_A, "처음 설명", true, hash(created));
        asActive(MATE_A);

        JsonNode report = ok(putExplanation(ROOM, id(created), hash(created), "고친 설명"));

        assertThat(member(report, MATE_A).get("confirmed").asBoolean()).isFalse();
        assertThat(member(report, MATE_A).get("explanation").asString()).isEqualTo("고친 설명");
        // 서비스가 explain 과 함께 cancelConfirmation 을 불러야 DB에서도 취소된다(Task 1 리뷰 이월 사항)
        assertThat(confirmedAt(id(created), MATE_A)).isNull();
        assertThat(report.get("status").asString()).isEqualTo("AWAITING_CONFIRMATIONS");
    }

    // Ruling 10: READY여도 설명 수정은 허용하되 본인 확인을 취소하고 확인 대기로 되돌린다(전원 확인 기준이 깨지므로)
    @Test
    @DisplayName("READY에서 설명을 고치면 본인 확인이 취소되고 스냅샷 상태가 AWAITING_CONFIRMATIONS로 돌아간다")
    void READY에서_설명을_고치면_확인이_취소되고_AWAITING으로_돌아간다() throws Exception {
        JsonNode created = createReport();
        seedConfirmation(id(created), OWNER, null, true, hash(created));
        seedConfirmation(id(created), MATE_B, null, true, hash(created));
        asActive(MATE_A);
        assertThat(ok(putConfirmation(ROOM, id(created), hash(created))).get("status").asString())
                .isEqualTo("READY");

        JsonNode report = ok(putExplanation(ROOM, id(created), hash(created), "뒤늦은 설명"));

        assertThat(report.get("status").asString()).isEqualTo("AWAITING_CONFIRMATIONS");
        assertThat(statusOf(id(created))).isEqualTo("AWAITING_CONFIRMATIONS");
        assertThat(confirmedAt(id(created), MATE_A)).isNull();
        // 다른 팀원의 확인은 그대로다
        assertThat(member(report, OWNER).get("confirmed").asBoolean()).isTrue();
        // 다시 확인하면 READY가 된다
        assertThat(ok(putConfirmation(ROOM, id(created), hash(created))).get("status").asString())
                .isEqualTo("READY");
    }

    // Ruling 11: 확인 대상이 아닌 LEFT 사용자는 GET뿐 아니라 PUT도 존재를 숨겨 404
    @Test
    @DisplayName("확인 대상이 아닌 LEFT 사용자의 설명·확인 PUT은 404이고 저장하지 않는다")
    void 대상이_아닌_탈퇴자의_PUT은_404() throws Exception {
        JsonNode created = createReport();
        asLeft(OUTSIDER);

        putExplanation(ROOM, id(created), hash(created), "몰래 설명").andExpect(status().isNotFound());
        putConfirmation(ROOM, id(created), hash(created)).andExpect(status().isNotFound());

        assertThat(confirmationCount()).isZero();
    }

    @Test
    @DisplayName("한 팀원의 설명 수정은 다른 팀원의 확인·설명·해시와 스냅샷 해시를 바꾸지 않는다")
    void 설명_수정은_남의_확인과_해시를_바꾸지_않는다() throws Exception {
        JsonNode created = createReport();
        seedConfirmation(id(created), OWNER, "방장 설명", true, hash(created));
        seedConfirmation(id(created), MATE_B, "팀원이 설명", true, hash(created));
        Map<String, Object> ownerBefore = confirmationRow(id(created), OWNER);
        Map<String, Object> mateBBefore = confirmationRow(id(created), MATE_B);
        asActive(MATE_A);

        JsonNode report = ok(putExplanation(ROOM, id(created), hash(created), "내 설명"));

        assertThat(confirmationRow(id(created), OWNER)).isEqualTo(ownerBefore);
        assertThat(confirmationRow(id(created), MATE_B)).isEqualTo(mateBBefore);
        assertThat(member(report, OWNER).get("confirmed").asBoolean()).isTrue();
        assertThat(member(report, MATE_B).get("confirmed").asBoolean()).isTrue();
        assertThat(report.get("contentHash").asString()).isEqualTo(hash(created));
        assertThat(jdbc.queryForObject("select content_hash from report_snapshots where id = ?", String.class,
                Long.parseLong(id(created)))).isEqualTo(hash(created));
    }

    @Test
    @DisplayName("확인 대상이 아닌 ACTIVE 팀원은 설명도 확인도 403이고 저장하지 않는다(조회는 가능하다)")
    void 대상이_아닌_팀원은_설명과_확인이_403() throws Exception {
        JsonNode created = createReport();
        // 리포트를 만든 뒤에 들어온 활성 팀원
        rooms.setActiveMembers(ROOM, List.of(OWNER, MATE_A, MATE_B, OUTSIDER));
        asActive(OUTSIDER);

        ok(getReport(ROOM, id(created)));
        putExplanation(ROOM, id(created), hash(created), "끼어든 설명").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        putConfirmation(ROOM, id(created), hash(created)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        assertThat(confirmationCount()).isZero();
    }

    @Test
    @DisplayName("방 구성원이 아닌 사람의 설명·확인은 403이다")
    void 구성원이_아니면_설명과_확인이_403() throws Exception {
        JsonNode created = createReport();
        currentMember.clear();

        putExplanation(ROOM, id(created), hash(created), "외부인 설명").andExpect(status().isForbidden());
        putConfirmation(ROOM, id(created), hash(created)).andExpect(status().isForbidden());

        assertThat(confirmationCount()).isZero();
    }

    // ---------------------------------------------------------------------------
    // A084 본인 확인
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("확인하면 200이고 본인 confirmed만 true가 되며 confirmed_at이 저장되고 전원이 아니라서 상태는 확인 대기이다")
    void 확인하면_본인만_확인_상태가_된다() throws Exception {
        JsonNode created = createReport();
        asActive(MATE_A);

        JsonNode report = ok(putConfirmation(ROOM, id(created), hash(created)));

        assertThat(member(report, MATE_A).get("confirmed").asBoolean()).isTrue();
        assertThat(member(report, OWNER).get("confirmed").asBoolean()).isFalse();
        assertThat(member(report, MATE_B).get("confirmed").asBoolean()).isFalse();
        assertThat(confirmedAt(id(created), MATE_A)).isNotNull();
        assertThat(report.get("status").asString()).isEqualTo("AWAITING_CONFIRMATIONS");
        assertThat(statusOf(id(created))).isEqualTo("AWAITING_CONFIRMATIONS");
    }

    @Test
    @DisplayName("확인의 contentHash가 스냅샷과 다르면 409 VERSION_CONFLICT이고 확인이 기록되지 않는다")
    void 확인_해시가_다르면_409() throws Exception {
        JsonNode created = createReport();
        asActive(MATE_A);

        putConfirmation(ROOM, id(created), WRONG_HASH).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));

        assertThat(confirmationCount()).isZero();
        assertThat(statusOf(id(created))).isEqualTo("AWAITING_CONFIRMATIONS");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"contentHash\":null}", "{\"contentHash\":\"HASH\",\"extra\":1}", ""})
    @DisplayName("확인 본문에 contentHash가 없거나 null이거나 정의되지 않은 필드가 있으면 400 VALIDATION_ERROR이다")
    void 확인_본문이_틀리면_400(String template) throws Exception {
        JsonNode created = createReport();
        asActive(MATE_A);

        mvc.perform(put(url(ROOM, id(created)) + "/my-confirmation").contentType("application/json")
                .content(template.replace("HASH", hash(created)))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        assertThat(confirmationCount()).isZero();
    }

    @Test
    @DisplayName("같은 사람이 두 번 확인해도 멱등이다: 둘 다 200, 확인 행은 1개, 확인 상태 유지")
    void 같은_사람의_재확인은_멱등() throws Exception {
        JsonNode created = createReport();
        asActive(MATE_A);

        ok(putConfirmation(ROOM, id(created), hash(created)));
        JsonNode second = ok(putConfirmation(ROOM, id(created), hash(created)));

        assertThat(member(second, MATE_A).get("confirmed").asBoolean()).isTrue();
        assertThat(jdbc.queryForObject("select count(*) from report_confirmations where report_id = ? "
                + "and member_id = ?", Integer.class, Long.parseLong(id(created)), MATE_A)).isEqualTo(1);
        assertThat(statusOf(id(created))).isEqualTo("AWAITING_CONFIRMATIONS");
    }

    @Test
    @DisplayName("필수 대상 전원이 확인한 마지막 요청이 상태를 READY로 바꾼다(그 전에는 확인 대기)")
    void 전원이_확인하면_READY() throws Exception {
        JsonNode created = createReport();
        seedConfirmation(id(created), OWNER, null, true, hash(created));
        asActive(MATE_A);
        JsonNode beforeLast = ok(putConfirmation(ROOM, id(created), hash(created)));
        assertThat(beforeLast.get("status").asString()).isEqualTo("AWAITING_CONFIRMATIONS");
        assertThat(statusOf(id(created))).isEqualTo("AWAITING_CONFIRMATIONS");

        asActive(MATE_B);
        JsonNode last = ok(putConfirmation(ROOM, id(created), hash(created)));

        assertThat(last.get("status").asString()).isEqualTo("READY");
        assertThat(statusOf(id(created))).isEqualTo("READY");
        for (JsonNode m : last.get("members")) {
            assertThat(m.get("confirmed").asBoolean()).isTrue();
        }
    }

    @Test
    @DisplayName("탈퇴한 대상도 필수 확인 대상이라, 활성 팀원이 모두 확인해도 탈퇴자가 확인하기 전에는 READY가 아니다")
    void 탈퇴한_대상이_확인하기_전에는_READY가_아니다() throws Exception {
        JsonNode created = createReport();
        rooms.setActiveMembers(ROOM, List.of(OWNER, MATE_A));
        seedConfirmation(id(created), OWNER, null, true, hash(created));
        asActive(MATE_A);

        JsonNode report = ok(putConfirmation(ROOM, id(created), hash(created)));

        assertThat(report.get("status").asString()).isEqualTo("AWAITING_CONFIRMATIONS");
        assertThat(statusOf(id(created))).isEqualTo("AWAITING_CONFIRMATIONS");

        asLeft(MATE_B);
        assertThat(ok(putConfirmation(ROOM, id(created), hash(created))).get("status").asString())
                .isEqualTo("READY");
    }

    @Test
    @DisplayName("마지막 두 확인이 동시에 와도 둘 다 200이고 READY 전이는 한 번만 일어나 최종 상태는 READY이다(행 잠금)")
    void 마지막_두_확인이_동시에_와도_READY는_한_번() throws Exception {
        for (int round = 0; round < 3; round++) {
            // 매 회차 새 버전을 만든다(이전 버전은 SUPERSEDED가 되어 영향을 주지 않는다)
            currentMember.signIn(ROOM, OWNER, true);
            JsonNode created = createReport();
            seedConfirmation(id(created), OWNER, null, true, hash(created));

            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            try {
                List<Future<Integer>> results = new ArrayList<>();
                for (long member : List.of(MATE_A, MATE_B)) {
                    Callable<Integer> task = () -> {
                        // MockMvc는 호출한 스레드에서 실행되므로 스레드 로컬 Fake로 요청자를 나눈다
                        currentMember.signInOnThisThread(ROOM, member, false);
                        rooms.setSubjectOnThisThread(ROOM, member);
                        try {
                            ready.countDown();
                            go.await();
                            return putConfirmation(ROOM, id(created), hash(created)).andReturn().getResponse()
                                    .getStatus();
                        } finally {
                            currentMember.clearThread();
                            rooms.clearThread();
                        }
                    };
                    results.add(pool.submit(task));
                }
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                go.countDown();
                for (Future<Integer> f : results) {
                    assertThat(f.get(30, TimeUnit.SECONDS)).isEqualTo(200);
                }
            } finally {
                pool.shutdownNow();
            }

            assertThat(statusOf(id(created))).isEqualTo("READY");
            assertThat(jdbc.queryForObject("select count(*) from report_confirmations where report_id = ? "
                    + "and confirmed_at is not null", Integer.class, Long.parseLong(id(created)))).isEqualTo(3);
        }
    }

    @Test
    @DisplayName("새 버전 생성과 마지막 확인이 동시에 와도 이전 버전은 SUPERSEDED로 끝나고 READY로 남지 않는다(생성도 행을 잠근다)")
    void 생성과_확인이_동시에_와도_이전_버전은_SUPERSEDED() throws Exception {
        for (int round = 0; round < 5; round++) {
            currentMember.signIn(ROOM, OWNER, true);
            JsonNode first = createReport();
            seedConfirmation(id(first), OWNER, null, true, hash(first));
            seedConfirmation(id(first), MATE_A, null, true, hash(first));

            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            try {
                // 하나는 마지막 확인자 12의 확인, 하나는 방장의 새 버전 생성이다
                Callable<Integer> confirmTask = () -> {
                    currentMember.signInOnThisThread(ROOM, MATE_B, false);
                    rooms.setSubjectOnThisThread(ROOM, MATE_B);
                    try {
                        ready.countDown();
                        go.await();
                        return putConfirmation(ROOM, id(first), hash(first)).andReturn().getResponse().getStatus();
                    } finally {
                        currentMember.clearThread();
                        rooms.clearThread();
                    }
                };
                Callable<Integer> createTask = () -> {
                    currentMember.signInOnThisThread(ROOM, OWNER, true);
                    try {
                        ready.countDown();
                        go.await();
                        return mvc.perform(post("/api/v1/rooms/{r}/reports", ROOM).header("Idempotency-Key", key())
                                .contentType("application/json").content(BODY)).andReturn().getResponse().getStatus();
                    } finally {
                        currentMember.clearThread();
                    }
                };
                Future<Integer> confirmed = pool.submit(confirmTask);
                Future<Integer> made = pool.submit(createTask);
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                go.countDown();
                // 확인은 먼저 이기면 200, 새 버전이 먼저 이기면 이전 버전이 SUPERSEDED라 409
                assertThat(confirmed.get(30, TimeUnit.SECONDS)).isIn(200, 409);
                assertThat(made.get(30, TimeUnit.SECONDS)).isEqualTo(201);
            } finally {
                pool.shutdownNow();
            }

            assertThat(statusOf(id(first))).isEqualTo("SUPERSEDED");
            assertThat(jdbc.queryForObject("select count(*) from report_snapshots where status = 'READY'",
                    Integer.class)).isZero();
            jdbc.execute("truncate table report_confirmations, report_snapshots restart identity cascade");
        }
    }

    // ---------------------------------------------------------------------------
    // 상태 규칙
    // ---------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"SUPERSEDED", "GENERATING", "GENERATED"})
    @DisplayName("SUPERSEDED·GENERATING·GENERATED 버전에 설명·확인은 409 INVALID_STATE이고 아무것도 저장되지 않는다")
    void 확인_가능한_상태가_아니면_409(String state) throws Exception {
        JsonNode created = createReport();
        jdbc.update("update report_snapshots set status = ? where id = ?", state, Long.parseLong(id(created)));
        asActive(MATE_A);

        putExplanation(ROOM, id(created), hash(created), "늦은 설명").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE"));
        putConfirmation(ROOM, id(created), hash(created)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE"));

        assertThat(confirmationCount()).isZero();
        assertThat(statusOf(id(created))).isEqualTo(state);
        // 조회는 어느 상태에서든 된다
        ok(getReport(ROOM, id(created)));
    }

    @Test
    @DisplayName("새 버전이 만들어져 SUPERSEDED가 된 이전 버전에 옛 해시로 확인하면 409 INVALID_STATE이다(새 버전은 확인 가능)")
    void 새_버전이_생기면_이전_버전은_확인_못_한다() throws Exception {
        JsonNode first = createReport();
        JsonNode second = createReport();
        asActive(MATE_A);

        putConfirmation(ROOM, id(first), hash(first)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE"));
        ok(putConfirmation(ROOM, id(second), hash(second)));

        assertThat(confirmedAt(id(first), MATE_A)).isNull();
        assertThat(confirmedAt(id(second), MATE_A)).isNotNull();
    }

    // ---------------------------------------------------------------------------
    // 응답 계약
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("응답 members의 explanation/confirmed는 report_confirmations 행과 일치하고, 행이 없는 팀원은 null/false이다")
    void 응답이_report_confirmations와_일치한다() throws Exception {
        JsonNode created = createReport();
        seedConfirmation(id(created), OWNER, "방장 설명", true, hash(created));
        seedConfirmation(id(created), MATE_A, "팀원일 설명", false, hash(created));
        // 팀원 12는 행이 없다
        asActive(MATE_B);

        // 각 응답은 받은 직후의 DB 상태와 비교한다(뒤 요청이 DB를 바꾸므로 한꺼번에 비교하면 앞 응답이 낡아 보인다)
        JsonNode viaGet = ok(getReport(ROOM, id(created)));
        assertMatchesDatabase(viaGet);
        JsonNode viaExplain = ok(putExplanation(ROOM, id(created), hash(created), "팀원이 설명"));
        assertMatchesDatabase(viaExplain);
        JsonNode viaConfirm = ok(putConfirmation(ROOM, id(created), hash(created)));
        assertMatchesDatabase(viaConfirm);
        assertThat(member(viaGet, OWNER).get("explanation").asString()).isEqualTo("방장 설명");
        assertThat(member(viaGet, OWNER).get("confirmed").asBoolean()).isTrue();
        assertThat(member(viaGet, MATE_A).get("confirmed").asBoolean()).isFalse();
        assertThat(member(viaGet, MATE_B).get("explanation").isNull()).isTrue();
        assertThat(member(viaConfirm, MATE_B).get("explanation").asString()).isEqualTo("팀원이 설명");
    }

    @Test
    @DisplayName("조회·설명·확인 응답은 openapi 필드만 가지며 score·rank·ranking·speech·complaint 키가 없다(PRD F-16)")
    void 응답에_점수_순위_키가_없다() throws Exception {
        JsonNode created = createReport();
        asActive(MATE_A);

        for (JsonNode report : List.of(ok(getReport(ROOM, id(created))),
                ok(putExplanation(ROOM, id(created), hash(created), "설명")),
                ok(putConfirmation(ROOM, id(created), hash(created))))) {
            assertThat(report.propertyNames()).containsExactlyInAnyOrder("id", "version", "contentHash", "status",
                    "courseName", "teamName", "periodStart", "periodEnd", "snapshotAt", "members", "pdfFileId");
            for (JsonNode m : report.get("members")) {
                assertThat(m.propertyNames()).containsExactlyInAnyOrder("memberId", "nickname", "initialTaskIds",
                        "receivedTaskIds", "completedOnTimeTaskIds", "completedLateTaskIds", "handedOverTaskIds",
                        "attendedMeetings", "totalMeetings", "evidenceEventIds", "explanation", "confirmed");
            }
            for (String forbidden : List.of("score", "rank", "ranking", "speech", "complaint")) {
                assertThat(keys(report)).as("금지 키 " + forbidden).noneMatch(k -> k.toLowerCase().contains(forbidden));
            }
        }
    }

    // ---------------------------------------------------------------------------
    // 도우미
    // ---------------------------------------------------------------------------

    // 방장으로 A081을 불러 새 버전을 만든다. 요청자는 방장으로 되돌아간다
    private JsonNode createReport() throws Exception {
        currentMember.signIn(ROOM, OWNER, true);
        return created(post("/api/v1/rooms/{r}/reports", ROOM).header("Idempotency-Key", key())
                .contentType("application/json").content(BODY));
    }

    // ACTIVE 팀원으로 요청한다: 로그인 정보와 팀원 ID가 모두 있다
    private void asActive(long memberId) {
        currentMember.signIn(ROOM, memberId, memberId == OWNER);
        rooms.setSubject(ROOM, memberId);
    }

    // 탈퇴한 팀원으로 요청한다: 구성원 확인(CurrentMemberPort)은 FORBIDDEN, 팀원 ID(ReportRoomPort)만 남아 있다
    private void asLeft(long memberId) {
        currentMember.clear();
        rooms.setSubject(ROOM, memberId);
    }

    private static String url(long room, String reportId) {
        return "/api/v1/rooms/" + room + "/reports/" + reportId;
    }

    private ResultActions getReport(long room, String reportId) throws Exception {
        return mvc.perform(get(url(room, reportId)));
    }

    private ResultActions putExplanation(long room, String reportId, String contentHash, String explanation)
            throws Exception {
        String body = json.writeValueAsString(Map.of("contentHash", contentHash, "explanation", explanation));
        return mvc.perform(put(url(room, reportId) + "/my-explanation").contentType("application/json").content(body));
    }

    private ResultActions putConfirmation(long room, String reportId, String contentHash) throws Exception {
        String body = json.writeValueAsString(Map.of("contentHash", contentHash));
        return mvc.perform(put(url(room, reportId) + "/my-confirmation").contentType("application/json")
                .content(body));
    }

    private JsonNode ok(ResultActions result) throws Exception {
        return json.readTree(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private JsonNode created(org.springframework.test.web.servlet.RequestBuilder request) throws Exception {
        return json.readTree(mvc.perform(request).andExpect(status().isCreated()).andReturn().getResponse()
                .getContentAsString());
    }

    private static String id(JsonNode report) {
        return report.get("id").asString();
    }

    private static String hash(JsonNode report) {
        return report.get("contentHash").asString();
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

    // 응답의 모든 팀원 항목이 DB의 report_confirmations와 같은지 본다(행이 없으면 null/false)
    private void assertMatchesDatabase(JsonNode report) {
        for (JsonNode m : report.get("members")) {
            long memberId = Long.parseLong(m.get("memberId").asString());
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "select explanation, confirmed_at from report_confirmations where report_id = ? and member_id = ?",
                    Long.parseLong(report.get("id").asString()), memberId);
            String explanation = rows.isEmpty() ? null : (String) rows.get(0).get("explanation");
            boolean confirmed = !rows.isEmpty() && rows.get(0).get("confirmed_at") != null;
            if (explanation == null) {
                assertThat(m.get("explanation").isNull()).as("팀원 " + memberId + " 설명").isTrue();
            } else {
                assertThat(m.get("explanation").asString()).as("팀원 " + memberId + " 설명").isEqualTo(explanation);
            }
            assertThat(m.get("confirmed").asBoolean()).as("팀원 " + memberId + " 확인").isEqualTo(confirmed);
        }
    }

    // 다른 팀원의 "이미 있는 상태"를 SQL로 만든다
    private void seedConfirmation(String reportId, long memberId, String explanation, boolean confirmed,
            String contentHash) {
        jdbc.update("""
                insert into report_confirmations (report_id, member_id, explanation, confirmed_at, content_hash,
                                                  created_at, updated_at)
                values (?, ?, ?, ?::timestamptz, ?, '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z')
                """, Long.parseLong(reportId), memberId, explanation, confirmed ? "2026-12-14T00:00:00Z" : null,
                contentHash);
    }

    private Map<String, Object> confirmationRow(String reportId, long memberId) {
        return jdbc.queryForMap("select explanation, confirmed_at, content_hash, updated_at "
                + "from report_confirmations where report_id = ? and member_id = ?", Long.parseLong(reportId),
                memberId);
    }

    private Object confirmedAt(String reportId, long memberId) {
        List<Object> rows = jdbc.queryForList("select confirmed_at from report_confirmations "
                + "where report_id = ? and member_id = ?", Object.class, Long.parseLong(reportId), memberId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private String explanationOf(String reportId, long memberId) {
        List<String> rows = jdbc.queryForList("select explanation from report_confirmations "
                + "where report_id = ? and member_id = ?", String.class, Long.parseLong(reportId), memberId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private int confirmationCount() {
        return jdbc.queryForObject("select count(*) from report_confirmations", Integer.class);
    }

    private int count() {
        return jdbc.queryForObject("select count(*) from report_snapshots", Integer.class);
    }

    private String statusOf(String reportId) {
        return jdbc.queryForObject("select status from report_snapshots where id = ?", String.class,
                Long.parseLong(reportId));
    }
}
