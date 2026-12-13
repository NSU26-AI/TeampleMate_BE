/*
 * 담당 후보 한 명의 순위 응답(openapi RankedAssignee). A094 rank_assignees가 배열로 돌려준다.
 * 값은 모두 AssignmentScorePolicy가 계산한 것이고 배열 순서가 곧 순위다.
 */
package com.teamplemate.task.dto;

import com.teamplemate.task.service.AssignmentScorePolicy;

public record RankedAssigneeResponse(String memberId, double score, String ruleVersion, Factors factors) {

    /**
     * 점수의 근거.
     *
     * @param skillMatch       요구 스킬 중 일치한 개수
     * @param availableMinutes 시험 주간을 반영한 가용 시간(분)
     * @param assignedMinutes  이미 맡고 있는 업무량(분)
     */
    public record Factors(int skillMatch, int availableMinutes, int assignedMinutes) {
    }

    public static RankedAssigneeResponse of(AssignmentScorePolicy.Ranked ranked) {
        return new RankedAssigneeResponse(String.valueOf(ranked.memberId()), ranked.score(), ranked.ruleVersion(),
                new Factors(ranked.skillMatch(), ranked.availableMinutes(), ranked.assignedMinutes()));
    }
}
