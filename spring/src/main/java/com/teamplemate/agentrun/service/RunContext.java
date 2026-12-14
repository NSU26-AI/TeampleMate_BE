/*
 * 살아 있는 에이전트 실행의 문맥. AgentRunService.requireRun이 돌려주며,
 * 다른 도메인은 AgentRun 엔티티 대신 이 값으로 호출 허용 여부를 판단한다.
 */
package com.teamplemate.agentrun.service;

import com.teamplemate.agentrun.entity.RunVisibility;

/**
 * @param trigger         실행을 만든 트리거
 * @param visibility      팀 공개(TEAM)인지 비공개(PRIVATE)인지
 * @param privateMemberId PRIVATE 실행의 소유자. TEAM이면 null
 * @param triggerKey      실행을 만든 사건의 키
 */
public record RunContext(TriggerType trigger, RunVisibility visibility, Long privateMemberId, String triggerKey) {
}
