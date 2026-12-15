/* 뽑힌 선택지. 결과 처리기가 도메인에 적용할 때 받는다. meetingId는 회의 시간 투표만 값이 있고 나머지는 null이다. */
package com.teamplemate.vote.service;

import java.util.Map;

public record VoteOutcome(long voteId, long roomId, Long meetingId, Long taskId, Long ruleProposalId, String action, String label,
        Map<String, Object> parameters) {
}
