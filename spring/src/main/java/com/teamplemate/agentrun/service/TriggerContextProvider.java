/*
 * 트리거 종류별로 에이전트 실행의 추가 문맥(RunLaunch.context)을 만들어 주는 제공자 인터페이스(이슈 #34 작업 7).
 *
 * 누가 부르나: AgentRunService.claim. 주입받은 제공자 목록에서 supports(trigger)가 맞는 것으로 context를 채운다.
 * 구현 위치: 데이터를 가진 도메인(conversation, task)이 각자 구현한다. agentrun은 다른 도메인의
 *            repository·entity를 직접 쓰지 않는다(CLAUDE.md 5절).
 *
 * 계약: contextFor는 예외 대신 빈 맵을 돌려준다(없는 ID, 숫자가 아닌 키, 다른 방, 1:1 메시지 등).
 *       고충 원문이 AI 문맥에 흘러가지 않게 하려는 것이다(CLAUDE.md 7절). 값은 문자열로만 담는다.
 */
package com.teamplemate.agentrun.service;

import java.util.Map;

public interface TriggerContextProvider {

    /** 이 제공자가 문맥을 만드는 트리거인지. */
    boolean supports(TriggerType trigger);

    /**
     * 문맥을 만든다.
     *
     * @param roomId     실행의 방. 자원의 방과 다르면 빈 맵이다
     * @param triggerKey 트리거 키(트리거마다 의미가 다르다)
     * @return 만들 수 없으면 빈 맵(예외를 던지지 않는다)
     */
    Map<String, String> contextFor(long roomId, String triggerKey);
}
