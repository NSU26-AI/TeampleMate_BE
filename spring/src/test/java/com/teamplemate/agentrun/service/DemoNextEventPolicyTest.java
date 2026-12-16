/*
 * DemoNextEventPolicy 단위 테스트(이슈 #149). DB 없이 "다음 상황" 계산 규칙만 확인한다.
 *
 * 막으려는 잘못: 지난 시각으로 되돌아가거나, 정각이 아닌 시각으로 옮겨 정기 점검이 안 만들어지거나,
 * 같은 시각 후보가 겹칠 때 결과가 흔들려 시연 재현성이 깨지는 것(PRD F-17, CLAUDE.md 7절).
 */
package com.teamplemate.agentrun.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.agentrun.service.DemoNextEventPolicy.Candidate;
import com.teamplemate.agentrun.service.DemoNextEventPolicy.EventKind;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DemoNextEventPolicyTest {

    private final DemoNextEventPolicy policy = new DemoNextEventPolicy();
    private static final Instant NOW = Instant.parse("2026-12-14T01:20:00Z");

    @Test
    @DisplayName("후보가 없으면 이동하지 않는다")
    void 후보가_없으면_비어_있다() {
        assertThat(policy.next(NOW, List.of())).isEmpty();
    }

    @Test
    @DisplayName("지났거나 지금과 같은 시각의 후보는 제외한다")
    void 지난_시각은_제외한다() {
        var next = policy.next(NOW, List.of(
                new Candidate(NOW.minusSeconds(1), EventKind.VOTE_CLOSE),
                new Candidate(NOW, EventKind.TASK_OVERDUE)));
        assertThat(next).isEmpty();
    }

    @Test
    @DisplayName("now 이후 가장 이른 후보를 고르고 정각으로 올림한다")
    void 가장_이른_후보를_정각으로_올림한다() {
        var next = policy.next(NOW, List.of(
                new Candidate(Instant.parse("2026-12-15T05:00:00Z"), EventKind.TASK_OVERDUE),
                new Candidate(Instant.parse("2026-12-14T03:10:00Z"), EventKind.VOTE_CLOSE),
                new Candidate(Instant.parse("2026-12-14T00:00:00Z"), EventKind.SCHEDULED_CHECK)));
        assertThat(next).isPresent();
        assertThat(next.get().target()).isEqualTo(Instant.parse("2026-12-14T04:00:00Z"));
        assertThat(next.get().kind()).isEqualTo(EventKind.VOTE_CLOSE);
    }

    @Test
    @DisplayName("이미 정각인 후보는 그대로 둔다")
    void 정각은_올림하지_않는다() {
        var next = policy.next(NOW, List.of(new Candidate(Instant.parse("2026-12-14T03:00:00Z"), EventKind.TASK_DUE_SOON)));
        assertThat(next.get().target()).isEqualTo(Instant.parse("2026-12-14T03:00:00Z"));
    }

    @Test
    @DisplayName("같은 시각이면 VOTE_CLOSE > TASK_OVERDUE > TASK_DUE_SOON > SCHEDULED_CHECK 순으로 종류를 정한다")
    void 동시각은_우선순위로_정한다() {
        Instant t = Instant.parse("2026-12-14T09:30:00Z");
        var all = List.of(new Candidate(t, EventKind.SCHEDULED_CHECK), new Candidate(t, EventKind.TASK_DUE_SOON),
                new Candidate(t, EventKind.TASK_OVERDUE), new Candidate(t, EventKind.VOTE_CLOSE));
        assertThat(policy.next(NOW, all).get().kind()).isEqualTo(EventKind.VOTE_CLOSE);
        assertThat(policy.next(NOW, all.subList(0, 3)).get().kind()).isEqualTo(EventKind.TASK_OVERDUE);
        assertThat(policy.next(NOW, all.subList(0, 2)).get().kind()).isEqualTo(EventKind.TASK_DUE_SOON);
        assertThat(policy.next(NOW, all.subList(0, 1)).get().kind()).isEqualTo(EventKind.SCHEDULED_CHECK);
    }

    @Test
    @DisplayName("SCHEDULED_CHECK는 폴백이다: 더 늦더라도 다른 후보가 있으면 그것을 고르고, 다른 후보가 없을 때만 고른다")
    void 정기_점검은_폴백으로만_쓴다() {
        var check = new Candidate(Instant.parse("2026-12-14T02:10:00Z"), EventKind.SCHEDULED_CHECK);
        var task = new Candidate(Instant.parse("2026-12-16T05:00:00Z"), EventKind.TASK_DUE_SOON);

        var withTask = policy.next(NOW, List.of(check, task)).get();
        assertThat(withTask.kind()).isEqualTo(EventKind.TASK_DUE_SOON);
        assertThat(withTask.target()).isEqualTo(Instant.parse("2026-12-16T05:00:00Z"));

        assertThat(policy.next(NOW, List.of(check)).get().kind()).isEqualTo(EventKind.SCHEDULED_CHECK);
        // 지난 비폴백 후보는 없는 것과 같다
        var pastTask = new Candidate(NOW.minusSeconds(5), EventKind.VOTE_CLOSE);
        assertThat(policy.next(NOW, List.of(check, pastTask)).get().kind()).isEqualTo(EventKind.SCHEDULED_CHECK);
    }
}
