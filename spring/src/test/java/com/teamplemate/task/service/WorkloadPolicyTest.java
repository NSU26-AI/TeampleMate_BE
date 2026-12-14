/*
 * 기간 몫 업무량 계산(이슈 #28 Task 5)의 수용 기준을 고정하는 단위 테스트. DB와 스프링 없이 돈다.
 *
 * 막으려는 잘못: 마감이 한참 뒤인 큰 업무가 이번 기간의 업무량에 통째로 들어가, 실제로는 여유 있는 팀원이
 * 배분 순위에서 밀리는 것. 반대로 밀린 일이 업무량에서 빠지는 것도 막는다.
 *
 * 계산식(task-5-brief)
 *   remaining = ceil(estimated * (100 - progress) / 100)
 *   dueAt <= until            -> remaining
 *   dueAt >  until > now      -> ceil(remaining * (until - now) / (dueAt - now))
 *   until <= now              -> 0
 */
package com.teamplemate.task.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class WorkloadPolicyTest {

    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");

    private final WorkloadPolicy policy = new WorkloadPolicy();

    @Test
    @DisplayName("기간 뒤에 마감인 업무는 기간 몫만 센다: 900분, 마감 30일 뒤, 3일 창이면 90분")
    void farDueCountsOnlyShare() {
        assertThat(policy.minutesIn(900, 0, days(30), NOW, days(3))).isEqualTo(90);
    }

    @Test
    @DisplayName("1800분, 마감 6일 뒤, 3일 창이면 절반인 900분")
    void halfWindowCountsHalf() {
        assertThat(policy.minutesIn(1800, 0, days(6), NOW, days(3))).isEqualTo(900);
    }

    @Test
    @DisplayName("마감이 기간 안이면 남은 분 전부: 100분, 마감 2일 뒤, 3일 창이면 100분")
    void dueInsideWindowCountsAll() {
        assertThat(policy.minutesIn(100, 0, days(2), NOW, days(3))).isEqualTo(100);
    }

    @Test
    @DisplayName("마감이 기간 끝과 같으면 남은 분 전부")
    void dueExactlyAtUntilCountsAll() {
        assertThat(policy.minutesIn(900, 0, days(3), NOW, days(3))).isEqualTo(900);
    }

    @Test
    @DisplayName("진행률만큼 뺀 남은 분을 센다: 300분, 50%면 150분")
    void progressReducesRemaining() {
        assertThat(policy.minutesIn(300, 50, days(2), NOW, days(3))).isEqualTo(150);
    }

    @Test
    @DisplayName("진행률 100%면 0분")
    void completedProgressIsZero() {
        assertThat(policy.minutesIn(300, 100, days(2), NOW, days(3))).isZero();
        assertThat(policy.minutesIn(300, 100, days(30), NOW, days(3))).isZero();
    }

    @Test
    @DisplayName("마감이 지난 밀린 일은 남은 분 전부")
    void overdueCountsAll() {
        assertThat(policy.minutesIn(900, 0, days(-5), NOW, days(3))).isEqualTo(900);
        assertThat(policy.minutesIn(900, 0, NOW, NOW, days(3))).isEqualTo(900);
    }

    @Test
    @DisplayName("이미 밀린 일은 기간 끝이 그 마감보다 앞이어도 남은 분 전부")
    void overdueCountsAllEvenWhenWindowEndsEarlier() {
        assertThat(policy.minutesIn(900, 0, days(-1), NOW, days(-5))).isEqualTo(900);
        assertThat(policy.minutesIn(300, 50, NOW, NOW, days(-5))).isEqualTo(150);
    }

    @Test
    @DisplayName("기간 끝이 지금이거나 지났으면, 그 뒤가 마감인 업무는 0분")
    void emptyWindowIsZero() {
        assertThat(policy.minutesIn(900, 0, days(30), NOW, NOW)).isZero();
        assertThat(policy.minutesIn(900, 0, days(30), NOW, days(-1))).isZero();
    }

    @Test
    @DisplayName("남은 분과 기간 몫은 모두 올림한다")
    void roundsUp() {
        // 101분의 50% = 50.5 -> 51
        assertThat(policy.minutesIn(101, 50, days(2), NOW, days(3))).isEqualTo(51);
        // 100분 * 1일 / 3일 = 33.3 -> 34
        assertThat(policy.minutesIn(100, 0, days(3), NOW, days(1))).isEqualTo(34);
        // 남은 분을 먼저 올림한 뒤(51) 몫을 구해 다시 올림한다: 51 / 2 = 25.5 -> 26
        assertThat(policy.minutesIn(101, 50, days(2), NOW, days(1))).isEqualTo(26);
    }

    @Test
    @DisplayName("값이 커도 곱셈이 넘치지 않는다")
    void largeValuesDoNotOverflow() {
        assertThat(policy.minutesIn(1_000_000_000, 0, days(2_000), NOW, days(1_000))).isEqualTo(500_000_000);
    }

    private static Instant days(int days) {
        return NOW.plus(Duration.ofDays(days));
    }
}
