/*
 * complaint의 RuleVotePort 구현. 선택지는 모두 ADOPT_RULE(뽑힌 규칙을 채택)이다.
 *
 * 누가 부르나: RuleVoteService(A104·재게시). 호출자의 트랜잭션에 참여한다.
 * 무엇을 부르나: VoteService.
 */
package com.teamplemate.vote.port;

import com.teamplemate.complaint.port.RuleVotePort;
import com.teamplemate.shared.port.OpenedVote;
import com.teamplemate.vote.entity.VoteKind;
import com.teamplemate.vote.service.NewVote;
import com.teamplemate.vote.service.VoteService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class RuleVoteAdapter implements RuleVotePort {

    private final VoteService votes;

    public RuleVoteAdapter(VoteService votes) {
        this.votes = votes;
    }

    @Override
    public OpenedVote open(long roomId, long ruleProposalId, String title, List<String> optionLabels,
            Instant closesAt) {
        return votes.open(new NewVote(roomId, VoteKind.TEAM_RULE, null, ruleProposalId, title, closesAt,
                optionLabels.stream()
                        .map(label -> new NewVote.NewOption(label, "ADOPT_RULE", Map.of()))
                        .toList()));
    }
}
