/*
 * A107 응답(openapi ReviewResult). 판정과 사유만 담는다. 문구, 근거, 고충 연결은 넣지 않는다(CLAUDE.md 6절).
 */
package com.teamplemate.complaint.dto;

import com.teamplemate.complaint.entity.ProposalReview;
import java.util.List;

public record ReviewResultResponse(boolean passed, List<String> failureReasons) {

    public static ReviewResultResponse of(ProposalReview review) {
        return new ReviewResultResponse(review.isPassed(), review.getFailureReasons());
    }
}
