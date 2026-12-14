/*
 * 점유(claim)에 성공한 실행을 AI 서버에 넘기기 위한 값 묶음(이슈 #34).
 * AgentRunService.claim이 만들고, 실행 워커(Task 2 이후)가 AI 호출에 쓴다.
 *
 * @param threadId 체크포인트 스레드 ID. AI 규칙을 따른다: TEAM은 room:{roomId},
 *                 PRIVATE는 room:{roomId}:private:{memberId}. 엔티티의 checkpointThreadId(room-…)와 형식이 다르다.
 * @param context  AI에 넘길 추가 문맥. 지금은 항상 빈 맵이다(제공자는 이후 작업에서 추가).
 */
package com.teamplemate.agentrun.service;

import com.teamplemate.agentrun.entity.RunVisibility;
import java.util.Map;

public record RunLaunch(long runId, long roomId, TriggerType trigger, String triggerKey,
        RunVisibility visibility, Long privateMemberId, String threadId, Map<String, String> context) {
}
