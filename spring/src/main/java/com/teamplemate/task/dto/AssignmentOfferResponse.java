/*
 * 담당 제안 한 건의 응답(openapi AssignmentOffer). TaskAssignmentService가 만들고 A063·A064가 돌려준다.
 * 점수 근거의 세부 값과 거절 사유는 명세에 없으므로 내보내지 않는다.
 */
package com.teamplemate.task.dto;

import com.teamplemate.task.entity.TaskAssignment;

/** reason은 제안 이유다(거절 사유가 아니다). score와 scoreRuleVersion은 제안 시점에 저장한 값이다. */
public record AssignmentOfferResponse(String id, String taskId, String memberId, String status, String reason,
        double score, String scoreRuleVersion) {

    public static AssignmentOfferResponse of(TaskAssignment offer) {
        return new AssignmentOfferResponse(String.valueOf(offer.getId()), String.valueOf(offer.getTaskId()),
                String.valueOf(offer.getMemberId()), offer.getStatus().name(), offer.getReason(),
                offer.getScoreSnapshot().score(), offer.getScoreSnapshot().ruleVersion());
    }
}
