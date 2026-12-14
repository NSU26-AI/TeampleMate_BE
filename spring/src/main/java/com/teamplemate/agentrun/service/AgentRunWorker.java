/*
 * 점유한 실행을 AI 서버에서 돌리는 비동기 워커(이슈 #34).
 * @Async는 프록시로 동작하므로 self-invocation을 피해 별도 빈으로 둔다(spring.md).
 * 누가 부르나: RunQueuedListener(커밋 뒤). 무엇을 부르나: AgentRunService.claim/finish, AgentRunnerPort.run.
 *
 * 흐름: claim(없거나 이미 점유됐으면 끝) -> port.run -> finish(결과).
 * 예외(ApiException 포함, 모두 RuntimeException)는 밖으로 던지지 않는다. 던져 봐야 받을 호출자가 없고, 실행이 RUNNING으로 방치되므로 ERROR로 닫는다.
 * 로그에는 실행 ID와 예외 클래스명만 남긴다(예외 메시지·context에 고충 내용이 섞일 수 있다).
 */
package com.teamplemate.agentrun.service;

import com.teamplemate.agentrun.port.AgentRunnerPort;
import java.util.Optional;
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
        // 점유는 한 번만 성공한다. 빈 값이면 이미 다른 쪽이 돌리거나 없는 실행이다
        Optional<RunLaunch> launch = runs.claim(runId);
        if (launch.isEmpty()) {
            return;
        }
        RunOutcome outcome;
        try {
            outcome = runner.run(launch.get()).outcome();
        } catch (RuntimeException e) {
            log.warn("에이전트 실행 실패: runId={}, 예외={}", runId, e.getClass().getSimpleName());
            outcome = RunOutcome.ERROR;
        }
        runs.finish(runId, outcome);
    }
}
