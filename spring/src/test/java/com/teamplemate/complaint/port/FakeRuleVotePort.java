/* 테스트용 RuleVotePort. voteId와 optionId를 1부터 차례로 늘리고, 호출 인자를 기록한다. */
package com.teamplemate.complaint.port;

import com.teamplemate.shared.port.OpenedVote;
import com.teamplemate.shared.port.OpenedVote.OpenedOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

public final class FakeRuleVotePort implements RuleVotePort {

    /** 호출 한 번의 인자. */
    public record Call(long roomId, long ruleProposalId, String title, List<String> optionLabels, Instant closesAt) {}

    private final List<Call> calls = new ArrayList<>();
    // 투표가 달라도 optionId 는 겹치지 않아야 하므로 Fake 전체에서 하나로 센다.
    private long lastOptionId;

    @Override
    public OpenedVote open(long roomId, long ruleProposalId, String title, List<String> optionLabels, Instant closesAt) {
        // 호출 시점의 문구를 검증할 수 있도록 목록을 복사해 기록한다.
        calls.add(new Call(roomId, ruleProposalId, title, List.copyOf(optionLabels), closesAt));
        List<OpenedOption> opened = optionLabels.stream()
                .map(label -> new OpenedOption(++lastOptionId, label, "ADOPT_RULE"))
                .toList();
        return new OpenedVote(calls.size(), "OPEN", closesAt, opened);
    }

    public List<Call> calls() {
        return calls;
    }

    /** 넣은 값과 호출 기록을 모두 지운다. 컨텍스트를 함께 쓰는 테스트가 앞 테스트의 영향을 받지 않게 한다. */
    public void clear() {
        calls.clear();
        lastOptionId = 0;
    }
}
