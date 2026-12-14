/*
 * 에이전트 실행의 판단 기록을 읽는 서비스(A078).
 *
 * 누가 부르나: conversation의 MessageQueryService. 원본 메시지를 볼 수 있는지는 부르는 쪽이 먼저 확인한다.
 * 무엇을 부르나: AgentRunRepository, AgentStepRepository.
 *
 * 지키는 규칙: 타인의 PRIVATE 실행은 존재를 숨겨 404(CLAUDE.md 6절). 다른 방의 실행도 404.
 */
package com.teamplemate.agentrun.service;

import com.teamplemate.agentrun.dto.TraceResponse;
import com.teamplemate.agentrun.entity.AgentRun;
import com.teamplemate.agentrun.entity.AgentStep;
import com.teamplemate.agentrun.entity.RunVisibility;
import com.teamplemate.agentrun.repository.AgentRunRepository;
import com.teamplemate.agentrun.repository.AgentStepRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TraceQueryService {

    private static final String NO_ACTION = "추가 행동 없음";

    private final AgentRunRepository runs;
    private final AgentStepRepository steps;

    public TraceQueryService(AgentRunRepository runs, AgentStepRepository steps) {
        this.runs = runs;
        this.steps = steps;
    }

    /**
     * 실행 하나의 판단 기록.
     *
     * @param requesterMemberId 조회하는 팀원. PRIVATE 실행은 이 사람이 소유자여야 한다
     * @throws ApiException 그 방의 실행이 아니거나 타인의 PRIVATE 실행이면 RESOURCE_NOT_FOUND
     */
    @Transactional(readOnly = true)
    public TraceResponse trace(long roomId, long runId, long requesterMemberId) {
        AgentRun run = runs.findById(runId)
                .filter(found -> found.getRoomId() == roomId)
                .filter(found -> found.getVisibility() == RunVisibility.TEAM
                        || Objects.equals(found.getPrivateMemberId(), requesterMemberId))
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));

        List<AgentStep> recorded = steps.findByRunIdOrderBySequence(runId);
        // 최종 행동은 실제로 무언가를 바꾼 마지막 호출이다. 읽기와 거절된 쓰기는 행동이 아니다
        String finalAction = NO_ACTION;
        for (AgentStep step : recorded) {
            if (step.isWrite() && step.succeeded()) {
                finalAction = step.getReasonSummary();
            }
        }
        List<TraceResponse.Step> summaries = recorded.stream()
                .map(step -> new TraceResponse.Step(step.getSequence(), step.getToolName(), step.getReasonSummary(),
                        step.succeeded() ? "성공" : "거절: " + step.getResultCode()))
                .toList();
        return new TraceResponse(run.getTriggerKind().name(), summaries, finalAction, null);
    }
}
