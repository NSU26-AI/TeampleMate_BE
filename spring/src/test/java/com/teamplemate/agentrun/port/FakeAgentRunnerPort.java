/*
 * 테스트용 AgentRunnerPort. AI 서버를 부르지 않고 넣어 둔 결과(또는 예외)를 돌려준다.
 * 호출한 RunLaunch를 순서대로 기록하고 호출 수를 센다. 기본값은 COMPLETED.
 * 재개(resume) 호출은 실행(run)과 섞이지 않게 따로 기록한다(이슈 #51). 지정한 결과와 예외는 두 호출이 함께 쓴다.
 */
package com.teamplemate.agentrun.port;

import com.teamplemate.agentrun.service.RunLaunch;
import com.teamplemate.agentrun.service.RunOutcome;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

public final class FakeAgentRunnerPort implements AgentRunnerPort {

    private final List<RunLaunch> launches = new CopyOnWriteArrayList<>();

    private final List<RunLaunch> resumes = new CopyOnWriteArrayList<>();

    private volatile RunResult result = new RunResult(RunOutcome.COMPLETED);
    private volatile RuntimeException failure;
    // 호출되는 동안 실행하는 동작(예: 호출 중에 실행 상태를 바꾼다)
    private volatile Consumer<RunLaunch> duringRun;

    /** 이후 호출은 결과를 돌려주기 전에 주어진 동작을 실행한다. clear()가 지운다. */
    public void onRun(Consumer<RunLaunch> action) {
        duringRun = action;
    }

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
        if (duringRun != null) {
            duringRun.accept(launch);
        }
        if (failure != null) {
            throw failure;
        }
        return result;
    }

    @Override
    public RunResult resume(RunLaunch launch) {
        resumes.add(launch);
        if (failure != null) {
            throw failure;
        }
        return result;
    }

    /** 재개 호출에 넘어온 RunLaunch 목록(호출 순서). */
    public List<RunLaunch> resumes() {
        return resumes;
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
        resumes.clear();
        duringRun = null;
        returns(RunOutcome.COMPLETED);
    }
}
