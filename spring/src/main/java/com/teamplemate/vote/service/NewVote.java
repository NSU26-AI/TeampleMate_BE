/* 새 투표의 내용. 선택지 검증은 결과를 적용할 도메인(task, complaint)이 끝낸 뒤에 넘긴다. */
package com.teamplemate.vote.service;

import com.teamplemate.vote.entity.VoteKind;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public record NewVote(long roomId, VoteKind kind, Long meetingId, Long taskId, Long ruleProposalId, String title,
        Instant closesAt, List<NewOption> options) {

    /** 회의를 가리키지 않는 투표(재배분, 팀 규칙). meetingId는 null이다. */
    public NewVote(long roomId, VoteKind kind, Long taskId, Long ruleProposalId, String title, Instant closesAt,
            List<NewOption> options) {
        this(roomId, kind, null, taskId, ruleProposalId, title, closesAt, options);
    }

    /** 선택지 하나. parameters는 action별 실행 값이고 ADOPT_RULE이면 빈 Map이다. */
    public record NewOption(String label, String action, Map<String, Object> parameters) {
    }
}
