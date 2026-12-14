/*
 * 임시 어댑터: A 구현이 오면 지운다.
 * 투표 엔진은 A 도메인이 만든다. 아직 없으므로 503으로 알린다.
 * 가짜 투표 ID를 돌려주지 않는 이유: 게시한 것으로 저장돼 다시 게시할 수 없게 된다.
 */
package com.teamplemate.complaint.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.OpenedVote;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class UnavailableRuleVoteAdapter implements RuleVotePort {

    @Override
    public OpenedVote open(long roomId, long ruleProposalId, String title, List<String> optionLabels,
            Instant closesAt) {
        throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }
}
