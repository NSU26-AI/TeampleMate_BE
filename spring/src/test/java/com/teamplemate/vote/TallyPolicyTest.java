/* 개표 규칙: 단독 최다만 자동 확정, 동률·무투표는 방장이 고른다(ERD 4절 투표). */
package com.teamplemate.vote;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.vote.service.TallyPolicy;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class TallyPolicyTest {

    private final TallyPolicy policy = new TallyPolicy();

    @Test
    @DisplayName("최다 득표가 하나면 그 선택지가 뽑힌다")
    void singleWinner() {
        TallyPolicy.Tally tally = policy.tally(List.of(1L, 2L, 3L), Map.of(2L, 2, 1L, 1));

        assertThat(tally.winnerId()).isEqualTo(2L);
        assertThat(tally.noVotes()).isFalse();
    }

    @Test
    @DisplayName("동률이면 당선 없이 공동 1위만 남는다")
    void tie() {
        TallyPolicy.Tally tally = policy.tally(List.of(1L, 2L, 3L), Map.of(1L, 1, 3L, 1));

        assertThat(tally.winnerId()).isNull();
        assertThat(tally.tiedIds()).containsExactly(1L, 3L);
    }

    @Test
    @DisplayName("무투표면 모든 선택지가 후보다")
    void noVotes() {
        TallyPolicy.Tally tally = policy.tally(List.of(1L, 2L), Map.of());

        assertThat(tally.noVotes()).isTrue();
        assertThat(tally.winnerId()).isNull();
        assertThat(tally.tiedIds()).containsExactly(1L, 2L);
    }
}
