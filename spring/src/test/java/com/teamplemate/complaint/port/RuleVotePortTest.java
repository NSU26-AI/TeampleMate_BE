/* 규칙 투표 Fake가 A104 응답(Vote)과 같은 모양을 돌려주는지 고정한다. 게시 서비스 테스트가 이 값에 기대기 때문이다. */
package com.teamplemate.complaint.port;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.shared.port.OpenedVote;
import com.teamplemate.shared.port.OpenedVote.OpenedOption;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RuleVotePortTest {

    private static final Instant CLOSES = Instant.parse("2026-12-15T10:00:00Z");

    @Test
    @DisplayName("Fake는 voteId와 optionId를 1부터 늘리고 action은 ADOPT_RULE로 돌려준다")
    void fakeReturnsOpenedVote() {
        FakeRuleVotePort port = new FakeRuleVotePort();

        OpenedVote first = port.open(10L, 30L, "회의 규칙", List.of("찬성", "반대"), CLOSES);
        OpenedVote second = port.open(10L, 31L, "연락 규칙", List.of("찬성", "반대"), CLOSES);

        assertThat(first).isEqualTo(new OpenedVote(1L, "OPEN", CLOSES, List.of(
                new OpenedOption(1L, "찬성", "ADOPT_RULE"),
                new OpenedOption(2L, "반대", "ADOPT_RULE"))));
        assertThat(second.voteId()).isEqualTo(2L);
        assertThat(second.options()).extracting(OpenedOption::optionId).containsExactly(3L, 4L);
    }
}
