/*
 * 에이전트 실행이 어떻게 끝났는지를 나타내는 결과 종류(이슈 #34).
 * AI 서버의 실행 결과를 AgentRunService.finish가 받아 agent_runs 상태로 옮길 때 쓴다.
 */
package com.teamplemate.agentrun.service;

public enum RunOutcome {
    /** 그래프가 정상 종료했다. RUNNING이면 SUCCEEDED. */
    COMPLETED,
    /** 도구 호출 한도(8회·쓰기 3회)를 넘겼다. RUNNING이면 LIMITED. */
    TOOL_BUDGET_EXCEEDED,
    /** 쓰기 도구의 결과를 알 수 없다(응답 유실 등). 재시도하면 중복 쓰기 위험이라 FAILED로 닫는다. */
    TOOL_RESULT_UNKNOWN,
    /**
     * 사람의 응답(제보자 승인)을 기다리며 멈췄다. 상태는 A108의 interrupt가 이미 INTERRUPTED로 바꿨으므로 그대로 둔다.
     * 아직 RUNNING이면 중단 호출 없이 중단만 보고한 것이라 FAILED로 닫는다(승인이 올 곳이 없다).
     */
    INTERRUPTED,
    /** 시작 실패, 그래프 오류 등. FAILED로 닫는다(스레드풀 포화로 시작 못 한 QUEUED 실행도 포함). */
    ERROR
}
