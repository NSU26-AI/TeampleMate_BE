/*
 * 투표를 연 도구의 응답(openapi Vote). A102(재배분 투표)와 A104(규칙 투표)가 쓴다.
 * 두 도메인이 함께 써서 shared에 둔다.
 * 투표자 이름이나 출처는 담지 않는다(openapi Vote 설명).
 */
package com.teamplemate.shared.dto;

import com.teamplemate.shared.port.OpenedVote;
import java.time.Instant;
import java.util.List;

public record VoteResponse(String id, String roomId, String kind, String title, String status, Instant closesAt,
        List<Option> options, String myOptionId, String winningOptionId, boolean needsOwnerResolution) {

    /** 선택지 하나. count는 득표수다. */
    public record Option(String id, String label, String action, int count) {
    }

    /**
     * 방금 연 투표의 응답. 아직 아무도 투표하지 않았으므로 득표수는 0이고, 내 선택과 당선 선택지는 없다.
     */
    public static VoteResponse opened(long roomId, String kind, String title, OpenedVote vote) {
        List<Option> options = vote.options().stream()
                .map(option -> new Option(String.valueOf(option.optionId()), option.label(), option.action(), 0))
                .toList();
        return new VoteResponse(String.valueOf(vote.voteId()), String.valueOf(roomId), kind, title, vote.status(),
                vote.closesAt(), options, null, null, false);
    }
}
