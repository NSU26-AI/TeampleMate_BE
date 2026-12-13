/*
 * 내부 도구(/internal/v1/tools/*) 요청 본문이 공통으로 갖는 값. 모든 도구 요청 record가 구현한다.
 *
 * 누가 읽나: agentrun의 ToolCallAspect. 어느 실행의 호출인지 확인하고 판단 이유를 기록한다.
 * task, conversation의 DTO가 agentrun에 직접 의존하지 않도록 shared에 둔다.
 */
package com.teamplemate.shared.agent;

/** record의 접근자(runId() 등)가 곧 이 인터페이스의 구현이 된다. */
public interface ToolRequest {

    /** 문자열 BIGINT 실행 ID. */
    String runId();

    /** 문자열 BIGINT 방 ID. */
    String roomId();

    /** AI가 이 도구를 고른 짧은 이유. 선택 항목이라 null일 수 있고, 500자를 넘으면 400이다. */
    String reasonSummary();

    /**
     * reasonSummary가 비었을 때 대신 쓸 요청 안의 다른 문장. 그런 항목이 없는 도구는 null이다.
     * propose_assignee만 reason을 돌려준다.
     */
    default String fallbackReason() {
        return null;
    }
}
