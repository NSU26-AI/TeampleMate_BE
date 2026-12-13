/* 테스트용 ReassignVotePort. voteId와 optionId를 1부터 차례로 늘리고, 호출 인자를 기록한다. */
package com.teamplemate.task.port;

import com.teamplemate.shared.port.OpenedVote;
import com.teamplemate.shared.port.OpenedVote.OpenedOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

public final class FakeReassignVotePort implements ReassignVotePort {

    /** 호출 한 번의 인자. */
    public record Call(long roomId, long taskId, Instant closesAt, Options options) {}

    private final List<Call> calls = new ArrayList<>();
    // 투표가 달라도 optionId 는 겹치지 않아야 하므로 Fake 전체에서 하나로 센다.
    private long lastOptionId;

    @Override
    public OpenedVote open(long roomId, long taskId, Instant closesAt, Options options) {
        calls.add(new Call(roomId, taskId, closesAt, options));
        List<OpenedOption> opened = options.values().stream()
                .map(option -> new OpenedOption(++lastOptionId, option.label(), option.action().name()))
                .toList();
        // 지금까지의 호출 수가 곧 1부터 증가하는 voteId 다.
        return new OpenedVote(calls.size(), "OPEN", closesAt, opened);
    }

    public List<Call> calls() {
        return calls;
    }
}
