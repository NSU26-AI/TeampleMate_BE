/*
 * TaskProgressPolicy(할 일 진행률·상태·지연 정책, F-10)의 단위 테스트.
 *
 * 무엇을 검증하나: 체크리스트 단계 수로 진행률과 상태를 자동 계산하고, 마감 지남 여부를 판정하는 규칙.
 * 진행률은 LLM이나 사용자가 직접 넣는 값이 아니라 Spring 코드가 계산해야 한다(CLAUDE.md 7절).
 * DB나 스프링 컨테이너 없이 객체를 직접 만들고, 시각은 고정값을 넘겨 결과가 항상 같게 한다.
 */
package com.teamplemate.task.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teamplemate.task.entity.TaskStatus;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class TaskProgressPolicyTest {

    // 지연 판정의 기준이 되는 고정 "현재 시각". 실제 시계를 읽지 않는다.
    private static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");

    // 상태가 없는 순수 계산 객체라서 테스트끼리 영향을 주지 않는다.
    private final TaskProgressPolicy policy = new TaskProgressPolicy();

    @ParameterizedTest(name = "{0}/{1} 단계 -> {2}%, {3}")
    @CsvSource({
            "0, 3, 0, TODO",
            "1, 3, 33, IN_PROGRESS",
            "3, 3, 100, DONE"
    })
    @DisplayName("진행률과 상태는 체크한 단계 수로 자동 계산한다")
    void 진행률과_상태는_체크한_단계수로_계산한다(int completed, int total, int percent, TaskStatus status) {
        assertThat(policy.progressPercent(completed, total)).isEqualTo(percent);
        assertThat(policy.status(completed, total)).isEqualTo(status);
    }

    @Test
    @DisplayName("나누어 떨어지지 않는 진행률은 소수점 아래를 버린다")
    void 진행률은_소수점_아래를_버린다() {
        // 2/3 = 66.67% 를 67로 올리면 실제보다 많이 한 것처럼 보이므로 66으로 고정한다.
        assertThat(policy.progressPercent(2, 3)).isEqualTo(66);
    }

    @Test
    @DisplayName("하나라도 체크했으면 진행률이 0%로 버려져도 IN_PROGRESS다")
    void 진행률이_0으로_버려져도_체크했으면_진행중이다() {
        // 상태를 퍼센트로 판정하면 1/101 단계를 한 할 일이 TODO로 돌아가는 것을 막는다.
        assertThat(policy.progressPercent(1, 101)).isZero();
        assertThat(policy.status(1, 101)).isEqualTo(TaskStatus.IN_PROGRESS);
    }

    @ParameterizedTest(name = "completed={0}, total={1}")
    @CsvSource({
            "0, 0",
            "0, -1",
            "-1, 3",
            "4, 3"
    })
    @DisplayName("단계가 1개 미만이거나 완료 수가 0~전체 범위를 벗어나면 거절한다")
    void 잘못된_단계수는_거절한다(int completed, int total) {
        // 0으로 나누거나 100%를 넘는 진행률이 저장되는 것을 막는다.
        assertThatThrownBy(() -> policy.progressPercent(completed, total))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("마감 시각과 현재 시각이 같으면 아직 지연이 아니다")
    void 마감시각이_현재와_같으면_지연이_아니다() {
        assertThat(policy.isOverdue(false, NOW, NOW)).isFalse();
    }

    @Test
    @DisplayName("마감에서 1초라도 지나면 지연이다")
    void 마감이_1초_지나면_지연이다() {
        assertThat(policy.isOverdue(false, NOW.minusSeconds(1), NOW)).isTrue();
    }

    @Test
    @DisplayName("종료된 할 일은 마감이 지나도 지연이 아니다")
    void 종료된_할일은_지연이_아니다() {
        assertThat(policy.isOverdue(true, NOW.minusSeconds(1), NOW)).isFalse();
    }
}
