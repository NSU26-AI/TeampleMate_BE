/*
 * 에이전트 실행의 판단 기록을 읽는 서비스(A078).
 *
 * 누가 부르나: conversation의 MessageQueryService. 원본 메시지를 볼 수 있는지는 부르는 쪽이 먼저 확인한다.
 * 무엇을 부르나: AgentRunRepository, AgentStepRepository, ReviewSummaryPort(구현은 complaint).
 *
 * 지키는 규칙: 타인의 PRIVATE 실행은 존재를 숨겨 404(CLAUDE.md 6절). 다른 방의 실행도 404.
 * 팀이 보는 기록(TEAM 실행)에는 고충이 접수됐다는 것을 알 수 있는 내용을 담지 않는다(openapi Trace).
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
import java.util.stream.IntStream;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TraceQueryService {

    private static final String NO_ACTION = "추가 행동 없음";
    // 팀 기록에서 빼는 도구. 규칙 투표를 연 실행이 드러나면 고충에서 나온 제안인지 추측할 수 있다
    private static final String HIDDEN_FROM_TEAM = "create_rule_vote";

    private final AgentRunRepository runs;
    private final AgentStepRepository steps;

    private final ReviewSummaryPort reviews;

    public TraceQueryService(AgentRunRepository runs, AgentStepRepository steps, ReviewSummaryPort reviews) {
        this.runs = runs;
        this.steps = steps;
        this.reviews = reviews;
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

        boolean teamView = run.getVisibility() == RunVisibility.TEAM;
        // 걸러 낸 뒤의 목록으로만 최종 행동과 순번을 만든다. 숨긴 호출의 흔적이 남지 않게 한다
        List<AgentStep> visible = steps.findByRunIdOrderBySequence(runId).stream()
                .filter(step -> !teamView || !HIDDEN_FROM_TEAM.equals(step.getToolName()))
                .toList();
        // 최종 행동은 실제로 무언가를 바꾼 마지막 호출이다. 읽기와 거절된 쓰기는 행동이 아니다
        String finalAction = NO_ACTION;
        for (AgentStep step : visible) {
            if (step.isWrite() && step.succeeded()) {
                finalAction = step.getReasonSummary();
            }
        }
        // 팀 기록은 순번을 1부터 다시 매긴다. 번호가 비면 숨긴 호출이 있다는 것이 드러난다
        List<TraceResponse.Step> summaries = IntStream.range(0, visible.size())
                .mapToObj(index -> {
                    AgentStep step = visible.get(index);
                    return new TraceResponse.Step(teamView ? index + 1 : step.getSequence(), step.getToolName(),
                            step.getReasonSummary(), step.succeeded() ? "성공" : "거절: " + step.getResultCode());
                })
                .toList();
        return new TraceResponse(run.getTriggerKind().name(), summaries, finalAction,
                reviews.latestForRun(runId, teamView).orElse(null));
    }
}
