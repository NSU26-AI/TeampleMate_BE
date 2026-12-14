/*
 * 워커·리스너의 예외 처리를 고정하는 단위 테스트(이슈 #34 수정 라운드).
 * 막으려는 것: claim/finish 예외가 @Async 기본 핸들러로 새어 전체 예외가 로그에 남는 일(DB 오류에 값이 섞일 수 있다),
 * 실행이 RUNNING에 방치되는 일, 리스너의 finish 실패가 start() 호출자(고충 접수 등)로 전파되는 일.
 * 로그에는 실행 ID와 예외 클래스명만 남고 예외 메시지는 없어야 한다.
 */
package com.teamplemate.agentrun;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.teamplemate.agentrun.entity.RunVisibility;
import com.teamplemate.agentrun.port.AgentRunnerPort;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.AgentRunWorker;
import com.teamplemate.agentrun.service.RunLaunch;
import com.teamplemate.agentrun.service.RunOutcome;
import com.teamplemate.agentrun.service.RunQueued;
import com.teamplemate.agentrun.service.RunQueuedListener;
import com.teamplemate.agentrun.service.TriggerType;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskRejectedException;

class AgentRunWorkerFailureTest {

    private static final String SECRET = "고충-원문-비밀값";
    private static final RunLaunch LAUNCH = new RunLaunch(5L, 1L, TriggerType.REPLY, "k", RunVisibility.TEAM, null,
            "room:1", Map.of());

    private final AgentRunService runs = mock(AgentRunService.class);
    private final AgentRunnerPort runner = mock(AgentRunnerPort.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private Logger workerLog;
    private Logger listenerLog;

    @BeforeEach
    void attach() {
        appender.start();
        workerLog = (Logger) LoggerFactory.getLogger(AgentRunWorker.class);
        listenerLog = (Logger) LoggerFactory.getLogger(RunQueuedListener.class);
        workerLog.addAppender(appender);
        listenerLog.addAppender(appender);
    }

    @AfterEach
    void detach() {
        workerLog.detachAppender(appender);
        listenerLog.detachAppender(appender);
    }

    private String logs() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).reduce("", (a, b) -> a + b + "\n");
    }

    @Test
    @DisplayName("claim이 예외를 던져도 워커는 밖으로 던지지 않고, 로그에 메시지 없이 실행 ID와 클래스명만 남긴다")
    void claimFailureIsSwallowed() {
        when(runs.claim(5L)).thenThrow(new IllegalStateException(SECRET));

        assertThatCode(() -> new AgentRunWorker(runs, runner).execute(5L)).doesNotThrowAnyException();

        assertThat(logs()).contains("5").contains("IllegalStateException").doesNotContain(SECRET);
        assertThat(appender.list).allSatisfy(e -> assertThat(e.getThrowableProxy()).isNull());
    }

    @Test
    @DisplayName("finish가 예외를 던져도 삼키고, 실행이 방치되지 않도록 ERROR로 닫기를 한 번 더 시도한다")
    void finishFailureIsSwallowedAndRetriedAsError() {
        when(runs.claim(5L)).thenReturn(Optional.of(LAUNCH));
        when(runner.run(any())).thenReturn(new AgentRunnerPort.RunResult(RunOutcome.COMPLETED));
        doThrow(new IllegalStateException(SECRET)).when(runs).finish(5L, RunOutcome.COMPLETED);

        assertThatCode(() -> new AgentRunWorker(runs, runner).execute(5L)).doesNotThrowAnyException();

        verify(runs).finish(5L, RunOutcome.ERROR);
        assertThat(logs()).contains("IllegalStateException").doesNotContain(SECRET);
    }

    @Test
    @DisplayName("finish가 계속 실패해도 재시도는 한 번뿐이고 예외는 새지 않는다")
    void finishRetryFailureIsSwallowed() {
        when(runs.claim(5L)).thenReturn(Optional.of(LAUNCH));
        when(runner.run(any())).thenReturn(new AgentRunnerPort.RunResult(RunOutcome.COMPLETED));
        doThrow(new IllegalStateException(SECRET)).when(runs).finish(eq(5L), any());

        assertThatCode(() -> new AgentRunWorker(runs, runner).execute(5L)).doesNotThrowAnyException();

        verify(runs, times(2)).finish(eq(5L), any());
        assertThat(logs()).doesNotContain(SECRET);
    }

    @Test
    @DisplayName("리스너의 finish가 실패해도 예외가 start 호출자로 전파되지 않는다")
    void listenerFinishFailureDoesNotPropagate() {
        AgentRunWorker worker = mock(AgentRunWorker.class);
        doThrow(new TaskRejectedException("가득 참")).when(worker).execute(anyLong());
        doThrow(new IllegalStateException(SECRET)).when(runs).finish(5L, RunOutcome.ERROR);

        assertThatCode(() -> new RunQueuedListener(worker, runs).onRunQueued(new RunQueued(5L)))
                .doesNotThrowAnyException();

        verify(runs).finish(5L, RunOutcome.ERROR);
        assertThat(logs()).contains("IllegalStateException").doesNotContain(SECRET);
    }
}
