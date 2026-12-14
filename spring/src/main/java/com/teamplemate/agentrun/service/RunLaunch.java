/*
 * 점유(claim)에 성공한 실행을 AI 서버에 넘기기 위한 값 묶음(이슈 #34).
 * AgentRunService.claim과 claimResume이 만들고, 실행 워커가 AI 호출에 쓴다.
 *
 * @param threadId 체크포인트 스레드 ID. AI 규칙을 따른다: TEAM은 room:{roomId},
 *                 PRIVATE는 room:{roomId}:private:{memberId}, 그중 고충 처리 실행은 뒤에 :complaint:{complaintId}.
 *                 엔티티의 checkpointThreadId(room-…)와 형식이 다르다.
 * @param context  AI에 넘길 추가 문맥. 트리거별 제공자의 값과 서버 현재 시각(nowAt)이 들어 있다.
 *                 답장 글 같은 본문이 있을 수 있어 toString에는 찍지 않는다.
 */
package com.teamplemate.agentrun.service;

import com.teamplemate.agentrun.entity.RunVisibility;
import java.util.Map;

public record RunLaunch(long runId, long roomId, TriggerType trigger, String triggerKey,
        RunVisibility visibility, Long privateMemberId, String threadId, Map<String, String> context) {

    // 레코드 기본 toString은 context(팀원이 쓴 답장 글)까지 찍어 로그로 샌다. 식별 정보만 남긴다
    @Override
    public String toString() {
        return "RunLaunch[runId=" + runId + ", roomId=" + roomId + ", trigger=" + trigger
                + ", visibility=" + visibility + "]";
    }
}
