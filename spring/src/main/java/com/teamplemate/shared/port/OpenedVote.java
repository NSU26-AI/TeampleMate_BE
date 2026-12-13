/*
 * 투표를 연 결과. API A102(create_reassign_vote), A104(create_rule_vote)의 성공 응답이 Vote 라서
 * 투표 포트가 voteId 만이 아니라 응답에 필요한 값을 함께 돌려준다. 투표는 A 도메인 소유다.
 *
 * 누가 쓰나: task, complaint 의 투표 포트(ReassignVotePort, RuleVotePort)와 이를 부르는 service.
 */
package com.teamplemate.shared.port;

import java.time.Instant;
import java.util.List;

/**
 * 방금 열린 투표.
 *
 * @param voteId   투표 ID
 * @param status   투표 상태(명세 Vote.status. 막 연 투표는 OPEN)
 * @param closesAt 투표 마감 시각
 * @param options  선택지. 득표수는 방금 연 투표라 담지 않는다
 */
public record OpenedVote(long voteId, String status, Instant closesAt, List<OpenedOption> options) {

    public OpenedVote {
        options = List.copyOf(options);
    }

    /**
     * 투표 선택지 하나.
     *
     * @param optionId 선택지 ID
     * @param label    화면에 보이는 문구
     * @param action   POSTPONE, HANDOVER, REDUCE_SCOPE, ADOPT_RULE 중 하나(명세 Vote.options.action)
     */
    public record OpenedOption(long optionId, String label, String action) {}
}
