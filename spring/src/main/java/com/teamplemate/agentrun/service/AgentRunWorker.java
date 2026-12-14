/*
 * 점유한 실행을 AI 서버에서 돌리거나 재개하는 비동기 워커(이슈 #34, #51).
 * @Async는 프록시로 동작하므로 self-invocation을 피해 별도 빈으로 둔다(spring.md).
 * 누가 부르나: RunQueuedListener(커밋 뒤, execute), 고충 배치(시작하지 못한 실행의 execute, resume).
 * 무엇을 부르나: AgentRunService.claim/claimResume/finish, AgentRunnerPort.run/resume.
 *
 * 흐름: claim 또는 claimResume(점유 못 하면 끝) -> port.run 또는 port.resume -> finish(결과).
 * 예외(ApiException 포함, 모두 RuntimeException)는 밖으로 던지지 않는다. 던져 봐야 받을 호출자가 없고, 실행이 RUNNING으로 방치되므로 ERROR로 닫는다.
 * 로그에는 실행 ID와 예외 클래스명만 남긴다(예외 메시지·context에 고충 내용이 섞일 수 있다).
 */
package com.teamplemate.agentrun.service;

import com.teamplemate.agentrun.port.AgentRunnerPort;
import java.util.Optional;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

@Component
public class AgentRunWorker {

    private static final Logger log = LoggerFactory.getLogger(AgentRunWorker.class);

    private final AgentRunService runs;
    private final AgentRunnerPort runner;

    public AgentRunWorker(AgentRunService runs, AgentRunnerPort runner) {
        this.runs = runs;
        this.runner = runner;
    }

    /** 실행 하나를 점유해 끝까지 돌리고 결과로 닫는다. 지정 실행기(agentRunExecutor)에서 돈다. */
    @Async("agentRunExecutor")
    public void execute(long runId) {
        drive("", runId, runs::claim, runner::run);
    }

    /** 승인 대기로 멈춘 실행 하나를 점유해 이어서 돌리고 결과로 닫는다. 지정 실행기(agentRunExecutor)에서 돈다. */
    @Async("agentRunExecutor")
    public void resume(long runId) {
        drive("resume-", runId, runs::claimResume, runner::resume);
    }

    /**
     * 시작과 재개의 공통 흐름. 다른 것은 점유 방법과 AI 호출뿐이라 함수로 받는다
     * (Function은 "값 하나를 받아 값 하나를 돌려주는 메서드"를 넘기는 Java 문법이다).
     *
     * @param prefix 로그의 단계 이름 앞에 붙여 시작과 재개를 구분한다
     */
    private void drive(String prefix, long runId, Function<Long, Optional<RunLaunch>> claim,
            Function<RunLaunch, AgentRunnerPort.RunResult> call) {
        // @Async void의 예외는 기본 핸들러가 전체를 로그에 남긴다(DB 오류에 값이 섞일 수 있음). 모두 여기서 삼킨다
        Optional<RunLaunch> launch;
        try {
            // 점유는 한 번만 성공한다. 빈 값이면 이미 다른 쪽이 돌리거나 없는 실행이다
            launch = claim.apply(runId);
        } catch (RuntimeException e) {
            logFailure(prefix + "claim", runId, e);
            return;
        }
        if (launch.isEmpty()) {
            return;
        }
        RunOutcome outcome;
        try {
            outcome = call.apply(launch.get()).outcome();
        } catch (RuntimeException e) {
            logFailure(prefix + "run", runId, e);
            outcome = RunOutcome.ERROR;
        }
        try {
            runs.finish(runId, outcome);
        } catch (RuntimeException e) {
            logFailure(prefix + "finish", runId, e);
            // 실행이 RUNNING에 방치되지 않도록 FAILED로 닫는 시도를 한 번 더 한다. 실패하면 로그만 남긴다
            if (outcome != RunOutcome.ERROR) {
                try {
                    runs.finish(runId, RunOutcome.ERROR);
                } catch (RuntimeException retry) {
                    logFailure(prefix + "finish-retry", runId, retry);
                }
            }
        }
    }

    // 실행 ID와 예외 클래스명만 남긴다(메시지·원인에 값이 섞일 수 있다)
    private void logFailure(String step, long runId, RuntimeException e) {
        log.warn("에이전트 실행 {} 실패: runId={}, 예외={}", step, runId, e.getClass().getSimpleName());
    }
}
