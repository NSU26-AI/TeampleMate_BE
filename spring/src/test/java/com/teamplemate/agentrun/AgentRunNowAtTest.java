/*
 * claim이 모든 트리거의 context에 방 시계의 현재 시각(nowAt)을 넣는지 고정하는 통합 테스트(이슈 #34 최종 리뷰 수정).
 *
 * 배경: AI 모델은 "지금 시각"을 알 방법이 없어 재배분 투표의 closesAt이나 POSTPONE의 newDueAt을 과거·임의 값으로
 *       지어내 Spring이 400으로 거절했다. 그래서 claim이 context.nowAt(Instant.toString, 예 2026-12-14T11:00:00Z)을 넣는다.
 * 규칙: ① 제공자가 없는 트리거도 넣는다 ② 제공자가 예외를 던져 빈 맵으로 진행해도 넣는다
 *       ③ 제공자가 nowAt을 돌려줘도 claim의 값이 우선한다(덮어쓴다).
 * 제공자는 테스트용 가짜를 달아 쓴다. 실제 제공자(REPLY, ASSIGNMENT_REJECTED, MINUTES_READY, COMPLAINT_BATCH)와 지원 트리거가 겹치지 않게 한다.
 */
package com.teamplemate.agentrun;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.RunLaunch;
import com.teamplemate.agentrun.service.TriggerContextProvider;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.shared.port.FakeRoomClockPort;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class, AgentRunNowAtTest.ProvidersConfig.class})
class AgentRunNowAtTest {

    private static final long ROOM = 1L;
    private static final Instant NOW = Instant.parse("2026-12-14T11:00:00Z");

    /** PRE_SUBMISSION: nowAt을 직접 돌려주는 제공자(덮어쓰기 확인). VOTE_CLOSED: 예외를 던지는 제공자. */
    @TestConfiguration
    static class ProvidersConfig {
        @Bean
        TriggerContextProvider nowAtEchoProvider() {
            return new TriggerContextProvider() {
                @Override
                public boolean supports(TriggerType trigger) {
                    return trigger == TriggerType.PRE_SUBMISSION;
                }

                @Override
                public Map<String, String> contextFor(long roomId, String triggerKey) {
                    return Map.of("nowAt", "provider-value", "taskId", "5");
                }
            };
        }

        @Bean
        TriggerContextProvider throwingProvider() {
            return new TriggerContextProvider() {
                @Override
                public boolean supports(TriggerType trigger) {
                    return trigger == TriggerType.VOTE_CLOSED;
                }

                @Override
                public Map<String, String> contextFor(long roomId, String triggerKey) {
                    throw new IllegalStateException("제공자 오류");
                }
            };
        }
    }

    private final JdbcTemplate jdbc;
    private final AgentRunService runs;
    private final FakeRoomClockPort clock;

    @Autowired
    AgentRunNowAtTest(JdbcTemplate jdbc, AgentRunService runs, FakeRoomClockPort clock) {
        this.jdbc = jdbc;
        this.runs = runs;
        this.clock = clock;
    }

    @BeforeEach
    void reset() {
        jdbc.execute("truncate table agent_steps, agent_runs restart identity cascade");
        clock.clear();
        clock.setRoomNow(ROOM, NOW);
        clock.setRoomZone(ROOM, ZoneId.of("Asia/Seoul"));
    }

    @ParameterizedTest
    @EnumSource(TriggerType.class)
    @DisplayName("모든 트리거의 claim context에 방 시계의 현재 시각 nowAt이 들어 있다")
    void everyTriggerGetsNowAt(TriggerType trigger) {
        long runId = runs.start(ROOM, trigger, "key-1");

        RunLaunch launch = runs.claim(runId).orElseThrow();

        assertThat(launch.context()).containsEntry("nowAt", "2026-12-14T11:00:00Z");
    }

    @Test
    @DisplayName("제공자가 nowAt을 돌려줘도 claim의 값이 우선하고, 제공자의 다른 키는 그대로 남는다")
    void claimValueOverridesProviderValue() {
        long runId = runs.start(ROOM, TriggerType.PRE_SUBMISSION, "key-1");

        RunLaunch launch = runs.claim(runId).orElseThrow();

        assertThat(launch.context()).containsEntry("nowAt", "2026-12-14T11:00:00Z").containsEntry("taskId", "5");
    }

    @Test
    @DisplayName("제공자가 예외를 던져 빈 맵으로 진행해도 nowAt은 들어간다")
    void nowAtSurvivesProviderFailure() {
        long runId = runs.start(ROOM, TriggerType.VOTE_CLOSED, "key-1");

        RunLaunch launch = runs.claim(runId).orElseThrow();

        assertThat(launch.context()).containsOnlyKeys("nowAt");
        assertThat(launch.context()).containsEntry("nowAt", "2026-12-14T11:00:00Z");
    }

    @Test
    @DisplayName("nowAt은 방 시계 값을 따라간다(시계를 옮기면 값도 바뀐다)")
    void nowAtFollowsRoomClock() {
        clock.setRoomNow(ROOM, Instant.parse("2026-12-20T03:04:05.678Z"));
        long runId = runs.start(ROOM, TriggerType.HOURLY, "key-1");

        RunLaunch launch = runs.claim(runId).orElseThrow();

        assertThat(launch.context()).containsEntry("nowAt", "2026-12-20T03:04:05.678Z");
    }
}
