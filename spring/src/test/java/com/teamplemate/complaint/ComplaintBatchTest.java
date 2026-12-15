/*
 * 고충 처리 시각의 배치(실행 생성, 승인 만료, 실행 닫기, 승인분 재개)와 실행 문맥의 수용 기준을 고정하는
 * 통합 테스트(이슈 #51 작업 2).
 * 대상: ComplaintBatchScheduler, ComplaintBatchService.process, ComplaintClassificationService.classifyDue,
 *       ApprovalService.expireIfOverdue(process를 거쳐), ComplaintContextProvider(claim의 문맥을 거쳐),
 *       게시 실패 건의 직접 게시와 검토 실패 건의 재실행(이슈 #73).
 * 기준: task-2-brief, 계획 2026-12-15-complaint-retry, PRD F-13·F-20, ERD "익명 고충", API 명세 6절, CLAUDE.md 7절.
 *
 * 막으려는 것:
 *  - 접수하자마자 게시 흐름이 시작되거나, 스케줄러가 돌 때마다 같은 고충의 실행이 늘어나는 일
 *  - 승인하지 않았거나 다음 처리 시각이 오지 않은 고충을 재개하는 일, 같은 승인을 두 번 재개하는 일
 *  - 고충 원문이 AI 문맥이나 로그에 섞이는 일
 *  - 고충 하나, 방 하나의 실패가 나머지 처리를 멈추는 일
 *  - 검토나 게시가 한 번 실패한 고충이 영구히 멈추는 일, 반대로 진행 중인 실행에 재시도가 끼어드는 일
 *  - 재시도 때문에 투표가 두 번 열리거나 같은 처리 시각에 AI를 반복 호출하는 일
 *
 * 준비 방식: 고충·메시지·제안·승인은 SQL로 넣는다(접수 시각 created_at을 정해야 한다). 실행은 AgentRunService로
 * 만든다. 자동 시작(auto-start)은 꺼져 있어 새 실행은 QUEUED로 남고, 재개만 비동기 워커가 돌린다.
 * A 도메인(방 시계, 방 설정, 활성 방, 이름, 투표 엔진)과 AI(분류, 실행)는 Fake다. 방 시각은 서울 2026-12-14 기준이다.
 *
 * 스케줄러를 켠 설정(scheduling-enabled=true)으로 빈을 만든다. 1분 주기의 자동 호출이 끼어들지 않도록
 * 활성 방 목록은 스케줄러를 확인하는 테스트에서만 채우고 끝나면 비운다.
 */
package com.teamplemate.complaint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.port.FakeAgentRunnerPort;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.HourlyRunScheduler;
import com.teamplemate.agentrun.service.RunLaunch;
import com.teamplemate.agentrun.service.RunOutcome;
import com.teamplemate.agentrun.service.TriggerContextProvider;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.complaint.entity.ComplaintCategory;
import com.teamplemate.complaint.port.FakeComplaintClassifierPort;
import com.teamplemate.complaint.port.FakeMemberNamePort;
import com.teamplemate.complaint.port.FakeRoomSettingsPort;
import com.teamplemate.complaint.port.FakeRuleVotePort;
import com.teamplemate.complaint.service.ComplaintBatchScheduler;
import com.teamplemate.complaint.service.ComplaintBatchService;
import com.teamplemate.complaint.service.ComplaintClassificationService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.FakeActiveRoomPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import java.lang.reflect.Method;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(properties = "teamplemate.agent.scheduling-enabled=true")
@Import({PostgresTestConfig.class, BFakePortConfig.class})
@ExtendWith(OutputCaptureExtension.class)
class ComplaintBatchTest {

    // 투표 엔진(A 도메인)은 Fake로 바꿔 끼운다. 직접 게시가 투표를 몇 번 열었는지 센다
    @TestConfiguration(proxyBeanMethods = false)
    static class VoteConfig {
        @Bean
        @Primary
        FakeRuleVotePort fakeRuleVotePort() {
            return new FakeRuleVotePort();
        }
    }

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    // 로그에서 방 ID를 알아볼 수 있도록 흔하지 않은 번호를 쓴다
    private static final long BROKEN_ROOM = 7002L;
    private static final long ME = 10L;
    private static final long MATE = 11L;
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final Duration WAIT = Duration.ofSeconds(5);
    // "아무 일도 일어나지 않는다"를 확인할 때 지켜보는 시간
    private static final Duration QUIET = Duration.ofMillis(300);

    // 시험용 원문. 문맥과 로그 어디에도 나타나면 안 된다
    private static final String RAW = "시험용 원문 secret-raw-batch-91ab 입니다";
    private static final String RAW_MARKER = "secret-raw-batch-91ab";
    private static final String SUMMARY = "맡은 일이 늦어진다는 고충";
    private static final String HASH = "a".repeat(64);

    private final JdbcTemplate jdbc;
    private final ComplaintBatchService batch;
    private final ComplaintBatchScheduler scheduler;
    private final ComplaintClassificationService classification;
    private final AgentRunService runs;
    private final List<TriggerContextProvider> providers;
    private final FakeAgentRunnerPort runner;
    private final FakeComplaintClassifierPort classifier;
    private final FakeMemberNamePort memberNames;
    private final FakeRoomSettingsPort settings;
    private final FakeActiveRoomPort activeRooms;
    private final FakeRoomClockPort clock;
    private final FakeRuleVotePort votes;

    // 평소에는 실제 실행기 그대로 동작한다. 실행기 포화를 재개 한 건에만 만들 때 submit이 거절하도록 지정한다.
    // @Async 워커가 일을 맡길 때 부르는 것이 submit(Callable)이다(워커 빈은 @Async 프록시라 직접 가로챌 수 없다)
    @MockitoSpyBean(name = "agentRunExecutor")
    private ThreadPoolTaskExecutor executor;

    @Autowired
    ComplaintBatchTest(JdbcTemplate jdbc, ComplaintBatchService batch, ComplaintBatchScheduler scheduler,
            ComplaintClassificationService classification, AgentRunService runs,
            List<TriggerContextProvider> providers, FakeAgentRunnerPort runner,
            FakeComplaintClassifierPort classifier, FakeMemberNamePort memberNames, FakeRoomSettingsPort settings,
            FakeActiveRoomPort activeRooms, FakeRoomClockPort clock, FakeRuleVotePort votes) {
        this.jdbc = jdbc;
        this.batch = batch;
        this.scheduler = scheduler;
        this.classification = classification;
        this.runs = runs;
        this.providers = providers;
        this.runner = runner;
        this.classifier = classifier;
        this.memberNames = memberNames;
        this.settings = settings;
        this.activeRooms = activeRooms;
        this.clock = clock;
        this.votes = votes;
    }

    @BeforeEach
    void reset() {
        // 앞 테스트의 비동기 재개가 끝난 뒤에 행과 Fake를 비운다
        awaitExecutorIdle();
        activeRooms.clear();
        jdbc.execute("truncate table proposal_approvals, proposal_reviews, complaints, rule_proposals, followups, "
                + "messages, agent_steps, agent_runs restart identity cascade");
        runner.clear();
        classifier.clear();
        memberNames.clear();
        settings.clear();
        clock.clear();
        votes.clear();
        for (long roomId : new long[] {ROOM, OTHER_ROOM}) {
            now(roomId, "2026-12-14T10:00:00");
            clock.setRoomZone(roomId, SEOUL);
        }
    }

    @AfterEach
    void stopScheduling() {
        activeRooms.clear();
    }

    // ---------------------------------------------------------------------------
    // 처리 시각과 실행 생성
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("접수 직후와 처리 시각(21:00) 전에는 분류도 실행도 하지 않는다")
    void 처리_시각_전에는_실행이_없다() {
        receive(ROOM, ME, "2026-12-14T10:00:00");
        now(ROOM, "2026-12-14T20:59:59");

        batch.process(ROOM);

        assertThat(classifier.calls()).isEmpty();
        assertThat(count("agent_runs")).isZero();
    }

    @Test
    @DisplayName("처리 시각이 지나면 고충마다 제보자 소유의 PRIVATE 실행이 1개 생기고, 두 번 돌려도 늘지 않는다")
    void 지난_뒤에는_고충당_1개이고_두_번_돌려도_1개() {
        long first = receive(ROOM, ME, "2026-12-14T10:00:00");
        long second = receive(ROOM, MATE, "2026-12-14T11:00:00");
        // 앞 주기에 이미 분류됐지만 실행은 아직 없는 고충
        long classified = classified(ROOM, ME, "2026-12-14T12:00:00");
        // 다른 방의 고충은 이 방의 처리 대상이 아니다
        receive(OTHER_ROOM, ME, "2026-12-14T10:00:00");
        now(ROOM, "2026-12-14T21:00:00");

        batch.process(ROOM);
        batch.process(ROOM);

        assertThat(runRows()).containsExactly(
                complaintRunRow(ROOM, first, ME),
                complaintRunRow(ROOM, second, MATE),
                complaintRunRow(ROOM, classified, ME));
    }

    @Test
    @DisplayName("처리 시각 정각의 접수는 그날, 그 뒤의 접수는 다음 날 처리 시각에 처리한다")
    void 처리_시각_뒤_접수는_다음_날() {
        long onTime = receive(ROOM, ME, "2026-12-14T21:00:00");
        long late = receive(ROOM, MATE, "2026-12-14T21:00:01");
        // 분류 창(처리 시각 + 10분) 안의 시각이어야 분류가 일어난다
        now(ROOM, "2026-12-14T21:05:00");

        batch.process(ROOM);
        assertThat(runKeys()).containsExactly("complaint-" + onTime);
        assertThat(classifier.calls()).extracting(FakeComplaintClassifierPort.Call::complaintId)
                .containsExactly(onTime);

        now(ROOM, "2026-12-15T20:59:59");
        batch.process(ROOM);
        assertThat(runKeys()).containsExactly("complaint-" + onTime);

        now(ROOM, "2026-12-15T21:00:00");
        batch.process(ROOM);
        assertThat(runKeys()).containsExactly("complaint-" + onTime, "complaint-" + late);
    }

    @Test
    @DisplayName("처리 시각은 방 설정 값을 따른다(18:00으로 바꾼 방은 18:00에 처리)")
    void 방_설정의_처리_시각을_따른다() {
        long id = receive(ROOM, ME, "2026-12-14T10:00:00");
        settings.setComplaintBatchTime(ROOM, LocalTime.of(18, 0));
        now(ROOM, "2026-12-14T18:00:00");

        batch.process(ROOM);

        assertThat(runKeys()).containsExactly("complaint-" + id);
    }

    @Test
    @DisplayName("심각한 고충은 상담 안내로 끝나고(RESOLVED) 에이전트 실행을 만들지 않는다")
    void 심각한_고충은_실행을_만들지_않는다() {
        long id = receive(ROOM, ME, "2026-12-14T10:00:00");
        classifier.answer(id, ComplaintCategory.UNVERIFIABLE, "심각한 내용", true);
        now(ROOM, "2026-12-14T21:00:00");

        batch.process(ROOM);

        assertThat(complaintStatus(id)).isEqualTo("RESOLVED");
        assertThat(count("agent_runs")).isZero();
    }

    @Test
    @DisplayName("분류에 실패한 고충은 실행을 만들지 않고, 다음 주기에 다시 분류해 실행을 만든다")
    void 분류에_실패한_고충은_다음_주기에_다시_처리한다() {
        long failing = receive(ROOM, ME, "2026-12-14T10:00:00");
        long ok = receive(ROOM, MATE, "2026-12-14T11:00:00");
        classifier.fail(failing, new IllegalStateException("AI 서버 응답 없음"));
        now(ROOM, "2026-12-14T21:00:00");

        batch.process(ROOM);
        assertThat(runKeys()).containsExactly("complaint-" + ok);

        classifier.recover();
        batch.process(ROOM);
        assertThat(runKeys()).containsExactlyInAnyOrder("complaint-" + ok, "complaint-" + failing);
    }

    @Test
    @DisplayName("처리 시각 직후 10분 창 안에서는 분류에 실패해도 매분 다시 시도한다")
    void 창_안에서는_분류를_재시도한다() {
        long failing = receive(ROOM, ME, "2026-12-14T10:00:00");
        classifier.fail(failing, new IllegalStateException("AI 서버 응답 없음"));

        now(ROOM, "2026-12-14T21:00:00");
        batch.process(ROOM);
        now(ROOM, "2026-12-14T21:05:00");
        batch.process(ROOM);

        assertThat(classifier.calls()).hasSize(2);
    }

    @Test
    @DisplayName("처리 시각 + 10분 이후에는 분류가 계속 실패해도 1분 간격으로 돌려도 분류(원문 전송)를 하지 않는다")
    void 창_밖에서는_분류를_호출하지_않는다() {
        long failing = receive(ROOM, ME, "2026-12-14T10:00:00");
        classifier.fail(failing, new IllegalStateException("형식 오류"));

        for (int minute = 10; minute < 40; minute++) {
            now(ROOM, "2026-12-14T21:" + String.format("%02d", minute) + ":00");
            batch.process(ROOM);
        }

        assertThat(classifier.calls()).isEmpty();
        assertThat(complaintStatus(failing)).isEqualTo("RECEIVED");
    }

    @Test
    @DisplayName("창 경계: 처리 시각 정각은 포함하고 +10분 정각은 포함하지 않는다")
    void 창_경계() {
        receive(ROOM, ME, "2026-12-14T10:00:00");
        classifier.fail(1L, new IllegalStateException("실패"));

        now(ROOM, "2026-12-14T21:09:59");
        batch.process(ROOM);
        assertThat(classifier.calls()).hasSize(1);

        now(ROOM, "2026-12-14T21:10:00");
        batch.process(ROOM);
        assertThat(classifier.calls()).hasSize(1);

        classifier.clear();
        now(ROOM, "2026-12-14T21:00:00");
        batch.process(ROOM);
        assertThat(classifier.calls()).hasSize(1);
    }

    // ---------------------------------------------------------------------------
    // process(roomId, now) 오버로드(이슈 #64 작업 4): 데모 시간 이동이 정거장 시각을 넘겨 처리한다
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("process(roomId, now)에 방 시각과 같은 now를 넘기면 기존 process(roomId)와 같은 결과(고충당 실행 1개, 재호출해도 불변)다")
    void 오버로드는_기존_process와_같은_결과() {
        long first = receive(ROOM, ME, "2026-12-14T10:00:00");
        long second = receive(ROOM, MATE, "2026-12-14T11:00:00");
        long classified = classified(ROOM, ME, "2026-12-14T12:00:00");
        Instant now = at("2026-12-14T21:00:00");
        now(ROOM, "2026-12-14T21:00:00");

        batch.process(ROOM, now);
        batch.process(ROOM, now);

        assertThat(runRows()).containsExactly(
                complaintRunRow(ROOM, first, ME),
                complaintRunRow(ROOM, second, MATE),
                complaintRunRow(ROOM, classified, ME));
    }

    @Test
    @DisplayName("오버로드의 분류 창 판정은 방 시계가 아니라 넘긴 now를 쓴다(방 시계가 며칠 뒤여도 넘긴 21:05는 창 안)")
    void 오버로드는_넘긴_now로_창을_판정한다() {
        long failing = receive(ROOM, ME, "2026-12-14T10:00:00");
        classifier.fail(failing, new IllegalStateException("AI 서버 응답 없음"));
        // 방 시계는 이미 3일 뒤(데모 시간 이동 직후)다. 기존 process(roomId)라면 창 밖이라 분류하지 않는다
        now(ROOM, "2026-12-17T10:00:00");

        batch.process(ROOM, at("2026-12-14T21:05:00"));

        assertThat(classifier.calls()).extracting(FakeComplaintClassifierPort.Call::complaintId)
                .containsExactly(failing);
    }

    @Test
    @DisplayName("오버로드의 창 경계도 넘긴 now 기준이다: +10분 정각은 분류하지 않는다")
    void 오버로드의_창_경계() {
        long failing = receive(ROOM, ME, "2026-12-14T10:00:00");
        classifier.fail(failing, new IllegalStateException("실패"));
        now(ROOM, "2026-12-17T10:00:00");

        batch.process(ROOM, at("2026-12-14T21:10:00"));

        assertThat(classifier.calls()).isEmpty();
    }

    @Test
    @DisplayName("오버로드는 넘긴 now 기준 처리 시각까지 접수된 고충만 처리한다(방 시계가 뒤여도 그 뒤 접수는 건너뜀)")
    void 오버로드는_넘긴_now의_처리_시각까지만_처리한다() {
        long early = classified(ROOM, ME, "2026-12-14T12:00:00");
        // 12-14 21:00 처리 시각 이후에 접수된 고충은 12-14 정거장의 처리 대상이 아니다
        classified(ROOM, MATE, "2026-12-14T22:00:00");
        now(ROOM, "2026-12-17T10:00:00");

        batch.process(ROOM, at("2026-12-14T21:00:00"));

        assertThat(runKeys()).containsExactly("complaint-" + early);
    }

    @Test
    @DisplayName("창 밖에서도 이미 분류된 고충의 실행 시작, 승인 만료, 승인분 재개는 동작한다")
    void 창_밖에서도_나머지_단계는_동작한다() {
        long classified = classified(ROOM, ME, "2026-12-14T12:00:00");
        Waiting expired = waiting(MATE, "AWAITING_APPROVAL", "PENDING", "2026-12-14T21:30:00", null);
        Waiting approved = approved(ME, "2026-12-14T20:00:00");
        now(ROOM, "2026-12-14T22:00:00");

        batch.process(ROOM);

        assertThat(classifier.calls()).isEmpty();
        assertThat(runKeys()).contains("complaint-" + classified);
        assertThat(complaintStatus(expired.complaintId())).isEqualTo("EXPIRED");
        await().atMost(WAIT).untilAsserted(() -> assertThat(runner.resumes()).isNotEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNVERIFIED", "REVIEWING", "AWAITING_APPROVAL", "REJECTED", "PUBLISHED", "RESOLVED"})
    @DisplayName("RECEIVED가 아닌 고충에는 처리 시각이 지나도 새 실행을 만들지 않는다")
    void RECEIVED가_아니면_실행을_만들지_않는다(String status) {
        long id = classified(ROOM, ME, "2026-12-14T10:00:00");
        setComplaintStatus(id, status);
        now(ROOM, "2026-12-14T21:00:00");

        batch.process(ROOM);

        assertThat(count("agent_runs")).isZero();
    }

    @Test
    @DisplayName("classifyDue는 접수 시각이 cutoff 이하(같은 시각 포함)인 고충만 분류한다")
    void classifyDue는_cutoff까지만_분류한다() {
        long before = receive(ROOM, ME, "2026-12-14T20:00:00");
        long same = receive(ROOM, ME, "2026-12-14T21:00:00");
        long after = receive(ROOM, ME, "2026-12-14T21:00:01");

        int saved = classification.classifyDue(ROOM, at("2026-12-14T21:00:00"));

        assertThat(saved).isEqualTo(2);
        assertThat(classifier.calls()).extracting(FakeComplaintClassifierPort.Call::complaintId)
                .containsExactly(before, same)
                .doesNotContain(after);
    }

    // ---------------------------------------------------------------------------
    // 승인 만료와 거절
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("24시간이 지난 승인 대기는 처리 시각과 관계없이 EXPIRED가 되고, 게시 없이 실행이 닫힌다")
    void 만료된_승인은_EXPIRED이고_실행이_닫힌다() {
        Waiting waiting = waiting(ME, "AWAITING_APPROVAL", "PENDING", "2026-12-14T09:00:00", null);
        now(ROOM, "2026-12-14T10:00:00");

        batch.process(ROOM);

        assertThat(complaintStatus(waiting.complaintId())).isEqualTo("EXPIRED");
        assertThat(column("select status from rule_proposals")).isEqualTo("EXPIRED");
        assertThat(column("select status from proposal_approvals")).isEqualTo("EXPIRED");
        assertThat(runStatus(waiting.runId())).isEqualTo("SUCCEEDED");
        assertQuietlyNoResume();
        // 끝난 건을 다시 처리해도 예외가 없다
        assertThatCode(() -> batch.process(ROOM)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("기한이 남은 승인 대기는 그대로 두고 실행을 닫지도 재개하지도 않는다")
    void 기한이_남은_승인_대기는_그대로_둔다() {
        Waiting waiting = waiting(ME, "AWAITING_APPROVAL", "PENDING", "2026-12-15T09:00:00", null);
        now(ROOM, "2026-12-14T21:00:00");

        batch.process(ROOM);

        assertThat(complaintStatus(waiting.complaintId())).isEqualTo("AWAITING_APPROVAL");
        assertThat(column("select status from proposal_approvals")).isEqualTo("PENDING");
        assertQuietlyNoResume();
        assertThat(runStatus(waiting.runId())).isEqualTo("INTERRUPTED");
    }

    @ParameterizedTest
    @CsvSource({"REJECTED, REJECTED", "EXPIRED, EXPIRED"})
    @DisplayName("거절됐거나 이미 만료된 제안의 멈춘 실행은 재개하지 않고 닫는다")
    void 거절된_제안의_실행은_닫힌다(String status, String approvalStatus) {
        Waiting waiting = waiting(ME, status, approvalStatus, "2026-12-15T09:00:00",
                "REJECTED".equals(approvalStatus) ? "2026-12-14T09:30:00" : null);
        now(ROOM, "2026-12-14T10:00:00");

        batch.process(ROOM);

        assertThat(runStatus(waiting.runId())).isEqualTo("SUCCEEDED");
        assertQuietlyNoResume();
    }

    // ---------------------------------------------------------------------------
    // 승인분 재개
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("승인 뒤 다음 처리 시각 전에는 재개하지 않고, 지나면 한 번만 재개하며 제안 값을 문맥에 넘긴다")
    void 승인_뒤_다음_처리_시각_전에는_재개하지_않고_지나면_한_번_재개한다() {
        Waiting waiting = approved(ME, "2026-12-14T15:00:00");
        now(ROOM, "2026-12-14T20:59:59");

        batch.process(ROOM);
        assertQuietlyNoResume();
        assertThat(runStatus(waiting.runId())).isEqualTo("INTERRUPTED");

        now(ROOM, "2026-12-14T21:00:00");
        batch.process(ROOM);
        await().atMost(WAIT).untilAsserted(() -> assertThat(runStatus(waiting.runId())).isEqualTo("SUCCEEDED"));
        batch.process(ROOM);
        awaitExecutorIdle();

        assertThat(runner.resumes()).singleElement().satisfies(launch -> {
            assertThat(launch.runId()).isEqualTo(waiting.runId());
            assertThat(launch.context()).containsOnlyKeys("nowAt", "complaintId", "category", "summary",
                            "proposalId", "proposalVersion", "contentHash")
                    .containsEntry("complaintId", String.valueOf(waiting.complaintId()))
                    .containsEntry("proposalId", String.valueOf(waiting.proposalId()))
                    .containsEntry("proposalVersion", "1")
                    .containsEntry("contentHash", HASH);
            assertNoRaw(launch.context());
        });
        // 재개는 새 실행을 만들지 않는다
        assertThat(count("agent_runs")).isEqualTo(1);
    }

    @Test
    @DisplayName("처리 시각 뒤에 승인한 것은 그날이 아니라 다음 날 처리 시각에 재개한다")
    void 처리_시각_뒤_승인은_다음_날_재개한다() {
        Waiting waiting = approved(ME, "2026-12-14T21:30:00");
        now(ROOM, "2026-12-14T22:00:00");

        batch.process(ROOM);
        assertQuietlyNoResume();

        now(ROOM, "2026-12-15T21:00:00");
        batch.process(ROOM);

        await().atMost(WAIT).untilAsserted(() -> assertThat(runStatus(waiting.runId())).isEqualTo("SUCCEEDED"));
        assertThat(runner.resumes()).hasSize(1);
    }

    @Test
    @DisplayName("처리 시각 정각에 승인한 것은 그 처리 시각에 재개한다")
    void 처리_시각_정각의_승인은_바로_재개한다() {
        Waiting waiting = approved(ME, "2026-12-14T21:00:00");
        now(ROOM, "2026-12-14T21:00:00");

        batch.process(ROOM);

        await().atMost(WAIT).untilAsserted(() -> assertThat(runStatus(waiting.runId())).isEqualTo("SUCCEEDED"));
    }

    @ParameterizedTest
    @CsvSource({
            "AWAITING_APPROVAL, PENDING",
            "REVIEWING,         APPROVED",
            "PUBLISHED,         APPROVED"
    })
    @DisplayName("APPROVED가 아닌 고충의 실행은 재개하지 않는다")
    void APPROVED가_아닌_고충은_재개하지_않는다(String status, String approvalStatus) {
        // 승인 기록만 보고 재개하면 안 된다. 고충 상태가 APPROVED여야 한다
        waiting(ME, status, approvalStatus, "2026-12-15T09:00:00",
                "APPROVED".equals(approvalStatus) ? "2026-12-14T09:30:00" : null);
        now(ROOM, "2026-12-14T21:00:00");

        batch.process(ROOM);

        assertQuietlyNoResume();
    }

    @Test
    @DisplayName("재개가 실행기 포화로 거절돼도 다음 고충은 계속 재개하고, 거절된 것은 다음 주기에 다시 시도한다")
    void 재개가_거절돼도_다음_고충을_처리하고_다음_주기에_다시_시도한다() {
        Waiting first = approved(ME, "2026-12-14T15:00:00");
        Waiting second = approved(MATE, "2026-12-14T16:00:00");
        now(ROOM, "2026-12-14T21:00:00");
        // 첫 재개 요청만 거절되고 그 뒤는 실제 워커가 받는다(처리 순서에 기대지 않는다)
        doThrow(new TaskRejectedException("시험용 포화")).doCallRealMethod()
                .when(executor).submit(ArgumentMatchers.<Callable<Object>>any());

        assertThatCode(() -> batch.process(ROOM)).doesNotThrowAnyException();
        await().atMost(WAIT).untilAsserted(() -> assertThat(List.of(runStatus(first.runId()),
                runStatus(second.runId()))).containsExactlyInAnyOrder("SUCCEEDED", "INTERRUPTED"));
        assertThat(runner.resumes()).hasSize(1);

        batch.process(ROOM);

        await().atMost(WAIT).untilAsserted(() -> assertThat(List.of(runStatus(first.runId()),
                runStatus(second.runId()))).containsExactly("SUCCEEDED", "SUCCEEDED"));
        assertThat(runner.resumes()).extracting(RunLaunch::runId)
                .containsExactlyInAnyOrder(first.runId(), second.runId());
    }

    @Test
    @DisplayName("한 방의 재개가 거절돼도 다른 방의 고충은 처리한다")
    void 재개가_거절돼도_다른_방을_처리한다() {
        Waiting stuck = approved(ME, "2026-12-14T15:00:00");
        long otherComplaint = receive(OTHER_ROOM, MATE, "2026-12-14T10:00:00");
        now(ROOM, "2026-12-14T21:00:00");
        now(OTHER_ROOM, "2026-12-14T21:00:00");
        doThrow(new TaskRejectedException("시험용 포화"))
                .when(executor).submit(ArgumentMatchers.<Callable<Object>>any());
        activeRooms.setActiveRoomIds(ROOM, OTHER_ROOM);

        runScheduler();

        assertThat(runStatus(stuck.runId())).isEqualTo("INTERRUPTED");
        assertThat(runKeys()).contains("complaint-" + otherComplaint);
    }

    @Test
    @DisplayName("고충 하나의 처리 실패는 같은 방의 다른 고충과 뒤 단계를 막지 않고, 로그에는 ID와 예외 클래스만 남는다")
    void 고충_하나의_실패가_뒤_단계를_막지_않는다(CapturedOutput output) {
        // 제안 상태가 어긋나 만료 처리에서 예외가 나는 고충
        Waiting broken = waiting(ME, "AWAITING_APPROVAL", "PENDING", "2026-12-14T09:00:00", null);
        jdbc.update("update rule_proposals set status = 'DRAFT' where id = ?", broken.proposalId());
        Waiting expired = waiting(MATE, "AWAITING_APPROVAL", "PENDING", "2026-12-14T09:00:00", null);
        Waiting approved = approved(ME, "2026-12-14T15:00:00");
        now(ROOM, "2026-12-14T21:00:00");

        assertThatCode(() -> batch.process(ROOM)).doesNotThrowAnyException();

        assertThat(complaintStatus(expired.complaintId())).isEqualTo("EXPIRED");
        assertThat(runStatus(expired.runId())).isEqualTo("SUCCEEDED");
        await().atMost(WAIT).untilAsserted(() -> assertThat(runStatus(approved.runId())).isEqualTo("SUCCEEDED"));
        assertThat(output.getAll())
                .contains("complaintId=" + broken.complaintId(), "ApiException")
                .doesNotContain(RAW_MARKER);
    }

    @Test
    @DisplayName("승인 상태인데 제안이 없는 고충의 문맥은 예외 없이 빈 맵이다")
    void 제안이_없는_승인_고충의_문맥은_빈_맵() {
        long id = classified(ROOM, ME, "2026-12-14T10:00:00");
        setComplaintStatus(id, "APPROVED");
        TriggerContextProvider provider = providers.stream()
                .filter(found -> found.supports(TriggerType.COMPLAINT_BATCH))
                .findFirst()
                .orElseThrow();

        assertThat(provider.contextFor(ROOM, "complaint-" + id)).isEmpty();
    }

    // ---------------------------------------------------------------------------
    // 실행 문맥
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("문맥에는 고충 번호, 유형, 요약만 있고 원문은 문맥과 로그에 없다")
    void 문맥에는_유형과_요약만_있고_원문이_없다(CapturedOutput output) {
        long id = receive(ROOM, ME, "2026-12-14T10:00:00");
        classifier.answer(id, ComplaintCategory.DELAY, SUMMARY, false);
        now(ROOM, "2026-12-14T21:00:00");
        batch.process(ROOM);
        assertThat(runKeys()).containsExactly("complaint-" + id);

        RunLaunch launch = runs.claim(jdbc.queryForObject("select id from agent_runs", Long.class)).orElseThrow();

        assertThat(launch.context()).containsOnlyKeys("nowAt", "complaintId", "category", "summary")
                .containsEntry("complaintId", String.valueOf(id))
                .containsEntry("category", "DELAY")
                .containsEntry("summary", SUMMARY);
        assertNoRaw(launch.context());
        assertThat(output.getAll()).doesNotContain(RAW_MARKER);
    }

    @Test
    @DisplayName("다른 방의 키, 없는 고충, 형식이 틀린 키의 문맥은 예외 없이 빈 맵이다")
    void 다른_방의_키와_잘못된_키는_빈_맵() {
        long id = classified(ROOM, ME, "2026-12-14T10:00:00");
        List<TriggerContextProvider> found = providers.stream()
                .filter(provider -> provider.supports(TriggerType.COMPLAINT_BATCH))
                .toList();
        assertThat(found).hasSize(1);
        TriggerContextProvider provider = found.getFirst();

        // 정상 키는 값이 있어야 아래의 빈 맵이 의미가 있다
        assertThat(provider.contextFor(ROOM, "complaint-" + id)).containsKey("complaintId");
        assertThat(provider.contextFor(OTHER_ROOM, "complaint-" + id)).isEmpty();
        for (String key : new String[] {"complaint-999999", "complaint-", "complaint-abc", "complaint-" + id + "x",
                "complaint-99999999999999999999", "batch-" + id, String.valueOf(id)}) {
            assertThat(provider.contextFor(ROOM, key)).as("키 %s", key).isEmpty();
        }
        for (TriggerType other : TriggerType.values()) {
            if (other != TriggerType.COMPLAINT_BATCH) {
                assertThat(provider.supports(other)).as("트리거 %s", other).isFalse();
            }
        }
    }

    // ---------------------------------------------------------------------------
    // 게시 실패 건 직접 게시(이슈 #73 Task 1)
    // 승인 뒤 재개한 실행이 게시하지 못하고 끝나면 재개할 실행이 없다. 배치가 LLM 없이 직접 게시해야 한다
    // ---------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(value = RunOutcome.class, names = {"COMPLETED", "ERROR", "TOOL_BUDGET_EXCEEDED"})
    @DisplayName("실패로 끝난 실행의 승인 건은 배치가 게시한다(성공·실패·한도 초과로 끝난 실행, 두 번 돌려도 투표 1개)")
    void 실패로_끝난_실행의_승인_건은_배치가_게시한다(RunOutcome outcome) {
        Waiting waiting = approved(ME, "2026-12-14T15:00:00");
        passReview(waiting);
        endResumedRun(waiting.runId(), outcome);

        // 승인 뒤의 처리 시각 전에는 직접 게시도 하지 않는다
        now(ROOM, "2026-12-14T20:59:59");
        batch.process(ROOM);
        assertThat(votes.calls()).isEmpty();
        assertThat(complaintStatus(waiting.complaintId())).isEqualTo("APPROVED");

        now(ROOM, "2026-12-14T21:00:00");
        batch.process(ROOM);
        batch.process(ROOM);

        assertThat(complaintStatus(waiting.complaintId())).isEqualTo("PUBLISHED");
        assertThat(proposalStatus(waiting.proposalId())).isEqualTo("PUBLISHED");
        assertThat(votes.calls()).extracting(FakeRuleVotePort.Call::ruleProposalId)
                .containsExactly(waiting.proposalId());
        assertThat(count("messages where kind = 'VOTE'")).isOne();
        // LLM을 부르지 않고, 새 실행도 만들지 않는다
        assertQuietlyNoResume();
        assertThat(runner.launches()).isEmpty();
        assertThat(count("agent_runs")).isOne();
    }

    @Test
    @DisplayName("게시가 또 실패하면 APPROVED로 남고 다음 주기에 다시 시도하며, 다른 고충 처리를 막지 않는다")
    void 게시가_또_실패하면_APPROVED로_남고_다음_주기에_다시_시도한다(CapturedOutput output) {
        Waiting broken = approved(ME, "2026-12-14T15:00:00");
        passReview(broken);
        endResumedRun(broken.runId(), RunOutcome.ERROR);
        // 뒤에 있는 승인 건(멈춘 실행)은 앞의 게시 실패와 상관없이 재개해야 한다
        Waiting next = approved(MATE, "2026-12-14T16:00:00");
        votes.failWith(new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE));
        now(ROOM, "2026-12-14T21:00:00");

        assertThatCode(() -> batch.process(ROOM)).doesNotThrowAnyException();

        await().atMost(WAIT).untilAsserted(() -> assertThat(runStatus(next.runId())).isEqualTo("SUCCEEDED"));
        assertThat(votes.calls()).extracting(FakeRuleVotePort.Call::ruleProposalId)
                .containsExactly(broken.proposalId());
        assertThat(complaintStatus(broken.complaintId())).isEqualTo("APPROVED");
        assertThat(proposalStatus(broken.proposalId())).isEqualTo("APPROVED");
        assertThat(count("messages where kind = 'VOTE'")).isZero();
        assertThat(output.getAll())
                .contains("complaintId=" + broken.complaintId(), "ApiException")
                .doesNotContain(RAW_MARKER);

        // 다음 주기에도 다시 시도한다
        batch.process(ROOM);
        assertThat(votes.calls()).filteredOn(call -> call.ruleProposalId() == broken.proposalId()).hasSize(2);
        assertThat(complaintStatus(broken.complaintId())).isEqualTo("APPROVED");

        // 투표 엔진이 돌아오면 게시된다
        votes.clear();
        batch.process(ROOM);
        assertThat(complaintStatus(broken.complaintId())).isEqualTo("PUBLISHED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"QUEUED", "RUNNING"})
    @DisplayName("실행 중(QUEUED, RUNNING)인 승인 건은 직접 게시하지 않는다")
    void 실행_중인_승인_건은_직접_게시하지_않는다(String runState) {
        Waiting waiting = approved(ME, "2026-12-14T15:00:00");
        passReview(waiting);
        jdbc.update("update agent_runs set status = ? where id = ?", runState, waiting.runId());
        now(ROOM, "2026-12-14T21:00:00");

        batch.process(ROOM);

        assertThat(votes.calls()).isEmpty();
        assertThat(complaintStatus(waiting.complaintId())).isEqualTo("APPROVED");
        assertThat(proposalStatus(waiting.proposalId())).isEqualTo("APPROVED");
    }

    // 직접 게시가 도구 게시(A104)의 검사를 건너뛰는 지름길이 되면 안 된다(CLAUDE.md 7절)
    @ParameterizedTest
    @ValueSource(strings = {"NO_REVIEW", "REVIEW_NOT_PASSED", "NO_APPROVAL", "MEMBER_NAME"})
    @DisplayName("직접 게시도 검토 통과·제보자 승인·팀원 이름 검사를 통과하지 못하면 게시하지 않는다")
    void 직접_게시도_게시_검사를_통과해야_한다(String violation) {
        Waiting waiting = approved(ME, "2026-12-14T15:00:00");
        passReview(waiting);
        endResumedRun(waiting.runId(), RunOutcome.ERROR);
        switch (violation) {
            case "NO_REVIEW" -> jdbc.update("delete from proposal_reviews");
            case "REVIEW_NOT_PASSED" -> jdbc.update("update proposal_reviews set passed = false");
            // 해시가 다른 승인은 다른 내용에 대한 동의다
            case "NO_APPROVAL" -> jdbc.update("update proposal_approvals set content_hash = ?", "b".repeat(64));
            // 제안 문구('시험용 규칙 문구')에 들어 있는 낱말을 팀원 이름으로 둔다
            default -> memberNames.setNames(ROOM, List.of("규칙"));
        }
        now(ROOM, "2026-12-14T21:00:00");

        batch.process(ROOM);

        assertThat(votes.calls()).isEmpty();
        assertThat(complaintStatus(waiting.complaintId())).isNotEqualTo("PUBLISHED");
        assertThat(count("messages where kind = 'VOTE'")).isZero();
    }

    // ---------------------------------------------------------------------------
    // 검토 실패 건 재실행(이슈 #73 Task 2)
    // 검토가 429 등으로 실패하고 실행이 끝나면 고충은 REVIEWING에 남는다. 다음 처리 시각에 새 실행을 만든다
    // ---------------------------------------------------------------------------

    @ParameterizedTest
    @CsvSource({"DRAFT, ERROR", "DRAFT, COMPLETED", "DRAFT, TOOL_BUDGET_EXCEEDED", "REVIEW_FAILED, ERROR"})
    @DisplayName("검토가 실패한 고충은 다음 처리 시각에 새 실행을 만든다(제보자 소유 PRIVATE, 처리 시각당 1개)")
    void 검토가_실패한_고충은_다음_처리_시각에_새_실행을_만든다(String proposalStatus, RunOutcome outcome) {
        Waiting stuck = stuckReview(ME, proposalStatus, "2026-12-14T15:00:00", outcome);
        String original = "complaint-" + stuck.complaintId();
        now(ROOM, "2026-12-14T21:00:00");

        batch.process(ROOM);

        String retry = retryKey(stuck.complaintId(), "2026-12-14T21:00:00");
        assertThat(runKeys()).containsExactly(original, retry);
        assertThat(runRows().getLast()).isEqualTo(Map.of("room_id", ROOM, "trigger_kind", "COMPLAINT_BATCH",
                "trigger_key", retry, "visibility", "PRIVATE", "private_member_id", ME));

        // 두 번 돌려도 늘지 않고, QUEUED로 남은 재시도 실행은 다시 제출한다(실행기 포화 대비)
        batch.process(ROOM);
        assertThat(runKeys()).containsExactly(original, retry);
        await().atMost(WAIT).untilAsserted(() -> assertThat(runner.launches()).hasSize(1));
        awaitExecutorIdle();
        batch.process(ROOM);
        assertThat(runKeys()).containsExactly(original, retry);

        // 초안이 그대로면 다음 날 처리 시각에 한 번 더 시도한다
        now(ROOM, "2026-12-15T21:00:00");
        batch.process(ROOM);
        assertThat(runKeys()).containsExactly(original, retry,
                retryKey(stuck.complaintId(), "2026-12-15T21:00:00"));
    }

    // 처리 시각 직후에 실패한 검토를 곧바로 다시 돌리면 429가 1분마다 반복된다
    @ParameterizedTest
    @ValueSource(strings = {"2026-12-14T21:00:00", "2026-12-14T21:03:00"})
    @DisplayName("초안을 쓴 처리 시각에는 재시도하지 않고 다음 처리 시각에 재시도한다")
    void 같은_처리_시각에는_재시도하지_않는다(String draftedAt) {
        Waiting stuck = stuckReview(ME, "DRAFT", draftedAt, RunOutcome.ERROR);
        String original = "complaint-" + stuck.complaintId();

        now(ROOM, "2026-12-14T21:05:00");
        batch.process(ROOM);
        now(ROOM, "2026-12-15T20:59:59");
        batch.process(ROOM);
        assertThat(runKeys()).containsExactly(original);

        now(ROOM, "2026-12-15T21:00:00");
        batch.process(ROOM);
        assertThat(runKeys()).containsExactly(original, retryKey(stuck.complaintId(), "2026-12-15T21:00:00"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"QUEUED", "RUNNING", "INTERRUPTED"})
    @DisplayName("초안을 쓴 실행이 진행 중(QUEUED, RUNNING, INTERRUPTED)이면 재시도하지 않는다")
    void 초안_실행이_진행_중이면_재시도하지_않는다(String runState) {
        Waiting stuck = stuckReview(ME, "DRAFT", "2026-12-14T15:00:00", RunOutcome.ERROR);
        jdbc.update("update agent_runs set status = ?, ended_at = null where id = ?", runState, stuck.runId());
        now(ROOM, "2026-12-14T21:00:00");

        batch.process(ROOM);

        assertThat(runKeys()).containsExactly("complaint-" + stuck.complaintId());
    }

    // 처리 시각마다 새 키를 만들면, 앞 재시도 실행이 아직 끝나지 않았을 때 같은 고충을 두 실행이 함께 다룬다
    @ParameterizedTest
    @ValueSource(strings = {"QUEUED", "RUNNING"})
    @DisplayName("이전 재시도 실행이 남아 있으면(QUEUED, RUNNING) 다음 처리 시각에도 새로 만들지 않는다")
    void 이전_재시도_실행이_남아_있으면_새로_만들지_않는다(String runState) {
        Waiting stuck = stuckReview(ME, "DRAFT", "2026-12-14T15:00:00", RunOutcome.ERROR);
        String original = "complaint-" + stuck.complaintId();
        // 번호가 앞자리를 공유하는 다른 고충(1과 10)의 재시도 실행은 이 고충의 재시도를 막지 않는다
        String other = "complaint-" + stuck.complaintId() + "0-retry-1";
        runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, other, ME);
        now(ROOM, "2026-12-14T21:00:00");
        batch.process(ROOM);
        String retry = retryKey(stuck.complaintId(), "2026-12-14T21:00:00");
        assertThat(runKeys()).containsExactly(original, other, retry);
        if ("RUNNING".equals(runState)) {
            runs.claim(jdbc.queryForObject("select id from agent_runs where trigger_key = ?", Long.class, retry))
                    .orElseThrow();
        }

        now(ROOM, "2026-12-15T21:00:00");
        batch.process(ROOM);

        assertThat(runKeys()).containsExactly(original, other, retry);
        // QUEUED로 남은 것은 다시 제출하고, RUNNING은 건드리지 않는다
        if ("QUEUED".equals(runState)) {
            await().atMost(WAIT).untilAsserted(() -> assertThat(runner.launches()).hasSize(1));
        } else {
            awaitExecutorIdle();
            assertThat(runner.launches()).isEmpty();
        }
    }

    // AI 서버는 COMPLAINT_BATCH의 threadId가 context.complaintId의 고충 thread가 아니면 요청을 거절한다
    @Test
    @DisplayName("재시도 실행의 threadId는 처음 실행과 같은 고충별 thread다")
    void 재시도_실행의_threadId는_고충별이다() {
        long id = classified(ROOM, ME, "2026-12-13T10:00:00");
        long retry = runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "complaint-" + id + "-retry-1", ME);

        assertThat(runs.claim(retry).orElseThrow().threadId())
                .isEqualTo("room:" + ROOM + ":private:" + ME + ":complaint:" + id);
    }

    // HELD는 재작성 한도(최대 2회)를 다 쓴 것이고, 검토를 통과한 건의 승인 요청 실패는 이번 범위가 아니다
    @ParameterizedTest
    @ValueSource(strings = {"HELD", "REVIEW_PASSED"})
    @DisplayName("보류됐거나 검토를 통과한 제안의 고충은 검토를 재시도하지 않는다")
    void 보류됐거나_통과한_제안은_재시도하지_않는다(String proposalStatus) {
        Waiting stuck = stuckReview(ME, proposalStatus, "2026-12-14T15:00:00", RunOutcome.ERROR);
        now(ROOM, "2026-12-14T21:00:00");

        batch.process(ROOM);

        assertThat(runKeys()).containsExactly("complaint-" + stuck.complaintId());
    }

    @Test
    @DisplayName("재시도 실행은 고충 문맥(번호, 유형, 요약)을 받고 원문은 받지 않는다")
    void 재시도_실행은_고충_문맥을_받는다() {
        Waiting stuck = stuckReview(ME, "DRAFT", "2026-12-14T15:00:00", RunOutcome.ERROR);
        now(ROOM, "2026-12-14T21:00:00");
        batch.process(ROOM);
        assertThat(runKeys()).contains(retryKey(stuck.complaintId(), "2026-12-14T21:00:00"));

        RunLaunch launch = runs.claim(jdbc.queryForObject("select id from agent_runs where trigger_key = ?",
                Long.class, retryKey(stuck.complaintId(), "2026-12-14T21:00:00"))).orElseThrow();

        assertThat(launch.context()).containsOnlyKeys("nowAt", "complaintId", "category", "summary")
                .containsEntry("complaintId", String.valueOf(stuck.complaintId()))
                .containsEntry("category", "DELAY")
                .containsEntry("summary", SUMMARY);
        assertNoRaw(launch.context());
    }

    // ---------------------------------------------------------------------------
    // 초안 작성 전에 실패한 건 재실행(이슈 #73 Task 3)
    // 첫 실행이 초안을 쓰기 전에 429 등으로 끝나면 고충은 RECEIVED에 남고, 같은 키의 실행은 다시 돌지 않는다
    // ---------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(value = RunOutcome.class, names = {"COMPLETED", "ERROR", "TOOL_BUDGET_EXCEEDED"})
    @DisplayName("초안 전에 실패한 고충은 다음 처리 시각에 다시 실행한다(두 번 돌려도 1개)")
    void 초안_전에_실패한_고충은_다음_처리_시각에_다시_실행한다(RunOutcome outcome) {
        long id = classified(ROOM, ME, "2026-12-13T10:00:00");
        endedFirstRun(id, "2026-12-14T15:00:00", outcome);
        String original = "complaint-" + id;
        now(ROOM, "2026-12-14T21:00:00");

        batch.process(ROOM);

        String retry = retryKey(id, "2026-12-14T21:00:00");
        assertThat(runKeys()).containsExactly(original, retry);
        assertThat(runRows().getLast()).isEqualTo(Map.of("room_id", ROOM, "trigger_kind", "COMPLAINT_BATCH",
                "trigger_key", retry, "visibility", "PRIVATE", "private_member_id", ME));

        // QUEUED로 남은 재시도 실행은 다시 제출할 뿐 새로 만들지 않는다
        batch.process(ROOM);
        assertThat(runKeys()).containsExactly(original, retry);
        await().atMost(WAIT).untilAsserted(() -> assertThat(runner.launches()).hasSize(1));
        awaitExecutorIdle();
        batch.process(ROOM);
        assertThat(runKeys()).containsExactly(original, retry);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-12-14T21:00:00", "2026-12-14T21:03:00"})
    @DisplayName("초안 전에 실패해도 같은 처리 시각에는 재시도하지 않고 다음 처리 시각에 재시도한다")
    void 초안_전에_실패해도_같은_처리_시각에는_재시도하지_않는다(String endedAt) {
        long id = classified(ROOM, ME, "2026-12-13T10:00:00");
        endedFirstRun(id, endedAt, RunOutcome.ERROR);
        String original = "complaint-" + id;

        now(ROOM, "2026-12-14T21:05:00");
        batch.process(ROOM);
        now(ROOM, "2026-12-15T20:59:59");
        batch.process(ROOM);
        assertThat(runKeys()).containsExactly(original);

        now(ROOM, "2026-12-15T21:00:00");
        batch.process(ROOM);
        assertThat(runKeys()).containsExactly(original, retryKey(id, "2026-12-15T21:00:00"));
    }

    // ---------------------------------------------------------------------------
    // 스케줄러
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("스케줄러는 1분 간격(fixedDelay)으로 돌고 정기 점검과 같은 설정으로 끌 수 있다")
    void 스케줄러는_1분_간격이고_설정으로_끌_수_있다() {
        assertThat(scheduledMethod().getAnnotation(Scheduled.class).fixedDelay()).isEqualTo(60_000L);
        ConditionalOnProperty condition = ComplaintBatchScheduler.class.getAnnotation(ConditionalOnProperty.class);
        assertThat(condition)
                .isEqualTo(HourlyRunScheduler.class.getAnnotation(ConditionalOnProperty.class));
    }

    @Test
    @DisplayName("스케줄러는 활성 방만 처리한다")
    void 스케줄러는_활성_방을_처리한다() {
        long active = receive(ROOM, ME, "2026-12-14T10:00:00");
        receive(OTHER_ROOM, ME, "2026-12-14T10:00:00");
        now(ROOM, "2026-12-14T21:00:00");
        now(OTHER_ROOM, "2026-12-14T21:00:00");
        activeRooms.setActiveRoomIds(ROOM);

        runScheduler();

        assertThat(runKeys()).containsExactly("complaint-" + active);
    }

    @Test
    @DisplayName("한 방의 실패가 다른 방의 처리를 막지 않고, 로그에는 방 번호와 예외 클래스만 남는다")
    void 한_방의_실패가_다른_방을_막지_않는다(CapturedOutput output) {
        long first = receive(ROOM, ME, "2026-12-14T10:00:00");
        long last = receive(OTHER_ROOM, ME, "2026-12-14T10:00:00");
        now(ROOM, "2026-12-14T21:00:00");
        now(OTHER_ROOM, "2026-12-14T21:00:00");
        // 가운데 방은 방 시계 값이 없어 예외가 난다(Fake 계약)
        activeRooms.setActiveRoomIds(ROOM, BROKEN_ROOM, OTHER_ROOM);

        assertThatCode(this::runScheduler).doesNotThrowAnyException();

        assertThat(runKeys()).containsExactlyInAnyOrder("complaint-" + first, "complaint-" + last);
        assertThat(output.getAll())
                .contains(String.valueOf(BROKEN_ROOM), "IllegalStateException")
                .doesNotContain("Fake에 값을 넣지 않은 방", RAW_MARKER);
    }

    // ---------------------------------------------------------------------------
    // 준비·도우미
    // ---------------------------------------------------------------------------

    /** 멈춘 실행과 그 실행이 만든 제안을 가진 고충. */
    private record Waiting(long complaintId, long proposalId, long runId) {
    }

    private static Instant at(String seoulTime) {
        return LocalDateTime.parse(seoulTime).atZone(SEOUL).toInstant();
    }

    private static Timestamp timestamp(String seoulTime) {
        return seoulTime == null ? null : Timestamp.from(at(seoulTime));
    }

    private void now(long roomId, String seoulTime) {
        clock.setRoomNow(roomId, at(seoulTime));
    }

    // 원문 PRIVATE 메시지와 아직 분류하지 않은 RECEIVED 고충
    private long receive(long roomId, long reporter, String createdAt) {
        Timestamp created = timestamp(createdAt);
        long messageId = jdbc.queryForObject("insert into messages (room_id, sequence, visibility, "
                + "private_member_id, sender_member_id, sender_kind, kind, body, created_at, updated_at) "
                + "values (?, (select coalesce(max(sequence), 0) + 1 from messages where room_id = ?), 'PRIVATE', ?, "
                + "?, 'MEMBER', 'CHAT', ?, ?, ?) returning id",
                Long.class, roomId, roomId, reporter, reporter, RAW, created, created);
        return jdbc.queryForObject("insert into complaints (room_id, reporter_member_id, source_message_id, "
                + "status, created_at, updated_at) values (?, ?, ?, 'RECEIVED', ?, ?) returning id",
                Long.class, roomId, reporter, messageId, created, created);
    }

    // 분류(지연)까지 끝난 RECEIVED 고충
    private long classified(long roomId, long reporter, String createdAt) {
        long id = receive(roomId, reporter, createdAt);
        jdbc.update("update complaints set category = 'DELAY', summary = ? where id = ?", SUMMARY, id);
        return id;
    }

    /**
     * 승인 요청까지 간 고충을 만든다. 실행은 ROOM의 INTERRUPTED, 고충과 제안은 주어진 상태다.
     *
     * @param expiresAt   승인 기한(서울 시각)
     * @param respondedAt 응답 시각(서울 시각). 답이 없으면 null
     */
    private Waiting waiting(long reporter, String status, String approvalStatus, String expiresAt,
            String respondedAt) {
        long complaintId = classified(ROOM, reporter, "2026-12-13T10:00:00");
        long runId = runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "complaint-" + complaintId, reporter);
        runs.claim(runId).orElseThrow();
        runs.interrupt(runId);
        // 제안 상태에는 UNVERIFIED 같은 고충 전용 값이 없다. REVIEWING 고충의 제안은 REVIEW_PASSED다
        String proposalStatus = "REVIEWING".equals(status) ? "REVIEW_PASSED" : status;
        long proposalId = jdbc.queryForObject("insert into rule_proposals (room_id, source, complaint_id, "
                + "agent_run_id, version, text, options, content_hash, status, evidence_snapshot, created_at, "
                + "updated_at) values (?, 'COMPLAINT', ?, ?, 1, '시험용 규칙 문구', '[\"찬성\",\"반대\"]'::jsonb, ?, ?, "
                + "'{}'::jsonb, now(), now()) returning id",
                Long.class, ROOM, complaintId, runId, HASH, proposalStatus);
        jdbc.update("update complaints set status = ?, rule_proposal_id = ? where id = ?", status, proposalId,
                complaintId);
        jdbc.update("insert into proposal_approvals (proposal_id, proposal_version, content_hash, "
                + "reporter_member_id, status, expires_at, responded_at, created_at, updated_at) "
                + "values (?, 1, ?, ?, ?, ?, ?, now(), now())",
                proposalId, HASH, reporter, approvalStatus, timestamp(expiresAt), timestamp(respondedAt));
        return new Waiting(complaintId, proposalId, runId);
    }

    private Waiting approved(long reporter, String respondedAt) {
        return waiting(reporter, "APPROVED", "APPROVED", "2026-12-15T12:00:00", respondedAt);
    }

    // 검토 통과 기록을 남긴다. 직접 게시(A104와 같은 검사)는 이 기록이 있어야 한다
    private void passReview(Waiting waiting) {
        jdbc.update("insert into proposal_reviews (proposal_id, proposal_version, content_hash, attempt, passed, "
                + "failure_reasons, review_run_key, created_at, updated_at) "
                + "values (?, 1, ?, 0, true, '[]'::jsonb, ?, now(), now())",
                waiting.proposalId(), HASH, "review-" + waiting.proposalId());
    }

    // 승인 뒤 재개한 실행이 게시하지 못하고 끝난 상황을 실제 상태 전이로 만든다
    private void endResumedRun(long runId, RunOutcome outcome) {
        runs.claimResume(runId).orElseThrow();
        runs.finish(runId, outcome);
    }

    // 초안을 쓴 실행은 끝났는데 고충이 REVIEWING에 남은 상황(검토 A107이 실패했거나 재작성 전에 끝남)
    private Waiting stuckReview(long reporter, String proposalStatus, String draftedAt, RunOutcome outcome) {
        long complaintId = classified(ROOM, reporter, "2026-12-13T10:00:00");
        long runId = runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "complaint-" + complaintId, reporter);
        runs.claim(runId).orElseThrow();
        runs.finish(runId, outcome);
        long proposalId = jdbc.queryForObject("insert into rule_proposals (room_id, source, complaint_id, "
                + "agent_run_id, version, text, options, content_hash, status, evidence_snapshot, drafted_at, "
                + "created_at, updated_at) values (?, 'COMPLAINT', ?, ?, 1, '시험용 규칙 문구', "
                + "'[\"찬성\",\"반대\"]'::jsonb, ?, ?, '{}'::jsonb, ?, now(), now()) returning id",
                Long.class, ROOM, complaintId, runId, HASH, proposalStatus, timestamp(draftedAt));
        jdbc.update("update complaints set status = 'REVIEWING', rule_proposal_id = ? where id = ?", proposalId,
                complaintId);
        return new Waiting(complaintId, proposalId, runId);
    }

    // 고충의 첫 실행이 초안을 쓰지 않고 주어진 시각에 끝난 상황. 종료 시각은 방 시계로 적힌다
    private void endedFirstRun(long complaintId, String endedAt, RunOutcome outcome) {
        now(ROOM, endedAt);
        long runId = runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "complaint-" + complaintId, ME);
        runs.claim(runId).orElseThrow();
        runs.finish(runId, outcome);
    }

    // 재시도 실행의 키: complaint-{id}-retry-{처리 시각의 epoch 초}
    private static String retryKey(long complaintId, String cutoff) {
        return "complaint-" + complaintId + "-retry-" + at(cutoff).getEpochSecond();
    }

    private String proposalStatus(long proposalId) {
        return jdbc.queryForObject("select status from rule_proposals where id = ?", String.class, proposalId);
    }

    // 스케줄러의 메서드 이름은 정해진 것이 없어, @Scheduled가 붙은 메서드를 스케줄러처럼 직접 부른다
    private static Method scheduledMethod() {
        List<Method> methods = Arrays.stream(ComplaintBatchScheduler.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(Scheduled.class))
                .toList();
        assertThat(methods).as("@Scheduled 메서드").hasSize(1);
        return methods.getFirst();
    }

    private void runScheduler() {
        try {
            scheduledMethod().invoke(scheduler);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("스케줄러 호출 실패", e);
        }
    }

    private void awaitExecutorIdle() {
        await().atMost(WAIT).until(() -> executor.getActiveCount() == 0
                && executor.getThreadPoolExecutor().getQueue().isEmpty());
    }

    // 재개는 비동기라, 잠시 지켜보는 동안 한 번도 호출되지 않아야 한다
    private void assertQuietlyNoResume() {
        await().during(QUIET).atMost(WAIT).untilAsserted(() -> assertThat(runner.resumes()).isEmpty());
    }

    private static void assertNoRaw(Map<String, String> context) {
        assertThat(context.values()).noneMatch(value -> value.contains(RAW_MARKER));
    }

    private static Map<String, Object> complaintRunRow(long roomId, long complaintId, long reporter) {
        return Map.of("room_id", roomId, "trigger_kind", "COMPLAINT_BATCH",
                "trigger_key", "complaint-" + complaintId, "visibility", "PRIVATE", "private_member_id", reporter);
    }

    private List<Map<String, Object>> runRows() {
        return jdbc.queryForList("select room_id, trigger_kind, trigger_key, visibility, private_member_id "
                + "from agent_runs order by id");
    }

    private List<String> runKeys() {
        return jdbc.queryForList("select trigger_key from agent_runs order by id", String.class);
    }

    private String runStatus(long runId) {
        return jdbc.queryForObject("select status from agent_runs where id = ?", String.class, runId);
    }

    private String complaintStatus(long complaintId) {
        return jdbc.queryForObject("select status from complaints where id = ?", String.class, complaintId);
    }

    private void setComplaintStatus(long complaintId, String status) {
        jdbc.update("update complaints set status = ? where id = ?", status, complaintId);
    }

    private String column(String sql) {
        return jdbc.queryForObject(sql, String.class);
    }

    private long count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Long.class);
    }
}
