/* 뽑힌 선택지. 결과 처리기가 도메인에 적용할 때 받는다. */
package com.teamplemate.vote.service;

import java.util.Map;

public record VoteOutcome(long voteId, long roomId, Long taskId, Long ruleProposalId, String action, String label,
        Map<String, Object> parameters) {
}
