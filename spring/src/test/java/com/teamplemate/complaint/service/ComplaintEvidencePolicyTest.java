/*
 * 고충의 "확인된 근거" 기준(이슈 #30 작업 5, 사용자 승인 2026-12-14)을 고정하는 단위 테스트.
 * 횟수형 근거는 2건 이상, 업무 쏠림은 팀원 2명 이상이고 최댓값이 팀 평균의 1.5배 이상이다.
 */
package com.teamplemate.complaint.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ComplaintEvidencePolicyTest {

    private final ComplaintEvidencePolicy policy = new ComplaintEvidencePolicy();

    @Test
    @DisplayName("횟수 근거는 0·1건이면 부족하고 2건부터 충분하다")
    void countThreshold() {
        assertThat(policy.enoughCount(0)).isFalse();
        assertThat(policy.enoughCount(1)).isFalse();
        assertThat(policy.enoughCount(2)).isTrue();
        assertThat(policy.enoughCount(3)).isTrue();
    }

    @Test
    @DisplayName("업무량 최댓값이 팀 평균의 1.5배 이상이면(정확히 1.5배 포함) 쏠림이다")
    void imbalanceThreshold() {
        assertThat(policy.enoughImbalance(List.of(300, 100, 100))).isTrue();
        // 평균 200, 최댓값 300
        assertThat(policy.enoughImbalance(List.of(300, 100))).isTrue();
        assertThat(policy.enoughImbalance(List.of(120, 100, 100))).isFalse();
    }

    @Test
    @DisplayName("팀원이 2명 미만이거나 업무량이 모두 0이면 쏠림이 아니다")
    void imbalanceNeedsTeamAndWork() {
        assertThat(policy.enoughImbalance(List.of())).isFalse();
        assertThat(policy.enoughImbalance(List.of(500))).isFalse();
        assertThat(policy.enoughImbalance(List.of(0, 0, 0))).isFalse();
    }
}
