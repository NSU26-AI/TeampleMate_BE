/*
 * 테스트용 AgentRunnerPort. AI 서버를 부르지 않고 넣어 둔 결과(또는 예외)를 돌려준다.
 * 호출한 RunLaunch를 순서대로 기록하고 호출 수를 센다. 기본값은 COMPLETED.
 */
package com.teamplemate.agentrun.port;

import com.teamplemate.agentrun.service.RunLaunch;
import com.teamplemate.agentrun.service.RunOutcome;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public final class FakeAgentRunnerPort implements AgentRunnerPort {

    private final List<RunLaunch> launches = new CopyOnWriteArrayList<>();

    private volatile RunResult result = new RunResult(RunOutcome.COMPLETED);
    private volatile RuntimeException failure;

    /** 이후 호출은 주어진 결과를 돌려준다. 지정한 예외는 지워진다. */
    public void returns(RunOutcome outcome) {
        result = new RunResult(outcome);
        failure = null;
    }

    /** 이후 호출은 주어진 예외를 던진다. */
    public void fails(RuntimeException exception) {
        failure = exception;
    }

    @Override
    public RunResult run(RunLaunch launch) {
        launches.add(launch);
        if (failure != null) {
            throw failure;
        }
        return result;
    }

    /** 호출된 RunLaunch 목록(호출 순서). */
    public List<RunLaunch> launches() {
        return launches;
    }

    public int callCount() {
        return launches.size();
    }

    /** 기록과 지정값을 모두 지우고 기본값(COMPLETED)으로 되돌린다. */
    public void clear() {
        launches.clear();
        returns(RunOutcome.COMPLETED);
    }
}
