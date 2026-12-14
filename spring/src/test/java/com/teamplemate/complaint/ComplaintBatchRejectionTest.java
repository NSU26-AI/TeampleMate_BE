/*
 * 고충 실행이 실행기 포화로 시작되지 못해도 잃지 않는지 고정하는 통합 테스트(이슈 #51).
 * 대상: RunQueuedListener(거절 처리), ComplaintBatchService.process(다시 제출).
 *
 * 막으려는 것: 거절된 실행이 FAILED로 닫히면 키 complaint-<id>가 남아 다시 만들 수 없어,
 * 고충이 영원히 RECEIVED에 남는다.
 *
 * ComplaintBatchTest와 달리 자동 시작(auto-start)을 켠다. 거절은 생성 직후의 자동 시작에서 일어나기 때문이다.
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
import com.teamplemate.agentrun.service.RunLaunch;
import com.teamplemate.complaint.port.FakeComplaintClassifierPort;
import com.teamplemate.complaint.port.FakeMemberNamePort;
import com.teamplemate.complaint.port.FakeRoomSettingsPort;
import com.teamplemate.complaint.service.ComplaintBatchService;
import com.teamplemate.shared.port.FakeRoomClockPort;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(properties = "teamplemate.agent-run.auto-start=true")
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class ComplaintBatchRejectionTest {

    private static final long ROOM = 1L;
    private static final long ME = 10L;
    private static final Duration WAIT = Duration.ofSeconds(5);
    // 서울 2026-12-14 10:00(접수)과 21:00(처리 시각)
    private static final Instant RECEIVED_AT = Instant.parse("2026-12-14T01:00:00Z");
    private static final Instant BATCH_AT = Instant.parse("2026-12-14T12:00:00Z");

    private final JdbcTemplate jdbc;
    private final ComplaintBatchService batch;
    private final FakeAgentRunnerPort runner;
    private final FakeComplaintClassifierPort classifier;
    private final FakeMemberNamePort memberNames;
    private final FakeRoomSettingsPort settings;
    private final FakeRoomClockPort clock;

    // 실행기 포화는 submit이 거절하는 것으로 만든다
    @MockitoSpyBean(name = "agentRunExecutor")
    private ThreadPoolTaskExecutor executor;

    @Autowired
    ComplaintBatchRejectionTest(JdbcTemplate jdbc, ComplaintBatchService batch, FakeAgentRunnerPort runner,
            FakeComplaintClassifierPort classifier, FakeMemberNamePort memberNames, FakeRoomSettingsPort settings,
            FakeRoomClockPort clock) {
        this.jdbc = jdbc;
        this.batch = batch;
        this.runner = runner;
        this.classifier = classifier;
        this.memberNames = memberNames;
        this.settings = settings;
        this.clock = clock;
    }

    @BeforeEach
    void reset() {
        await().atMost(WAIT).until(() -> executor.getActiveCount() == 0
                && executor.getThreadPoolExecutor().getQueue().isEmpty());
        jdbc.execute("truncate table proposal_approvals, proposal_reviews, complaints, rule_proposals, followups, "
                + "messages, agent_steps, agent_runs restart identity cascade");
        runner.clear();
        classifier.clear();
        memberNames.clear();
        settings.clear();
        clock.clear();
        clock.setRoomNow(ROOM, BATCH_AT);
        clock.setRoomZone(ROOM, ZoneId.of("Asia/Seoul"));
    }

    @Test
    @DisplayName("포화로 거절된 새 고충 실행은 QUEUED로 남고, 다음 주기에 다시 제출돼 시작된다")
    void 거절된_새_실행은_다음_주기에_시작된다() {
        receive();
        doThrow(new TaskRejectedException("시험용 포화"))
                .when(executor).submit(ArgumentMatchers.<Callable<Object>>any());

        batch.process(ROOM);
        assertThat(runStatus()).isEqualTo("QUEUED");

        // 아직 포화면 다시 제출도 거절되지만 예외 없이 QUEUED로 남는다
        assertThatCode(() -> batch.process(ROOM)).doesNotThrowAnyException();
        assertThat(runStatus()).isEqualTo("QUEUED");

        doCallRealMethod().when(executor).submit(ArgumentMatchers.<Callable<Object>>any());
        batch.process(ROOM);

        await().atMost(WAIT).untilAsserted(() -> assertThat(runStatus()).isEqualTo("SUCCEEDED"));
        // 끝난 실행은 다시 제출하지 않는다
        batch.process(ROOM);
        assertThat(runner.launches()).extracting(RunLaunch::triggerKey).hasSize(1);
    }

    private String runStatus() {
        return jdbc.queryForObject("select status from agent_runs", String.class);
    }

    // 원문 PRIVATE 메시지와 아직 분류하지 않은 RECEIVED 고충
    private void receive() {
        Timestamp created = Timestamp.from(RECEIVED_AT);
        long messageId = jdbc.queryForObject("insert into messages (room_id, sequence, visibility, "
                + "private_member_id, sender_member_id, sender_kind, kind, body, created_at, updated_at) "
                + "values (?, 1, 'PRIVATE', ?, ?, 'MEMBER', 'CHAT', '시험용 원문', ?, ?) returning id",
                Long.class, ROOM, ME, ME, created, created);
        jdbc.update("insert into complaints (room_id, reporter_member_id, source_message_id, status, created_at, "
                + "updated_at) values (?, ?, ?, 'RECEIVED', ?, ?)", ROOM, ME, messageId, created, created);
    }
}
