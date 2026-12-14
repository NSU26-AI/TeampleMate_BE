/*
 * AI 서버에 에이전트 실행과 재개를 맡기는 포트(이슈 #34, #51).
 * 누가 부르나: 실행 워커(AgentRunWorker). 구현: HttpAgentRunnerAdapter(운영), FakeAgentRunnerPort(테스트).
 *
 * 실패(200 아님, 연결 실패, 시간 초과, 모르는 응답)는 구현체에 상관없이
 * ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE)로 알린다.
 */
package com.teamplemate.agentrun.port;

import com.teamplemate.agentrun.service.RunLaunch;
import com.teamplemate.agentrun.service.RunOutcome;

public interface AgentRunnerPort {

    /** 점유된 실행 하나를 AI 서버에서 끝까지 돌리고 종료 결과를 돌려준다. */
    RunResult run(RunLaunch launch);

    /**
     * 승인 대기로 멈췄던 실행을 같은 thread에서 이어 돌리고 종료 결과를 돌려준다.
     * 넘기는 값과 실패 의미는 run과 같다.
     */
    RunResult resume(RunLaunch launch);

    /** AI 서버가 알려 준 종료 결과. */
    record RunResult(RunOutcome outcome) {
    }
}
