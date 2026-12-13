/*
 * TaskRiskPolicy(할 일 위험도 정책, F-11)의 단위 테스트.
 *
 * 무엇을 검증하나: 에이전트는 위험한 할 일에만 질문하므로(PRD F-11), "무엇이 위험한가"를 코드로 고정한다.
 * 위험도는 LLM이 아니라 Spring이 계산한다(CLAUDE.md 7절).
 *
 * 점수: 마감 지남 100 / (지나지 않았고) 48시간 이내이며 진행률 50% 미만 70.
 * 마일스톤 72시간 이내 +20 은 위의 기본 점수가 0보다 클 때만 더한다. 마일스톤만으로는 위험하지 않다.
 * 마일스톤 마감은 날짜(milestones.due_on)뿐이라 방 timezone의 다음 날 00:00까지 남은 시간으로 잰다.
 * 시각은 모두 고정값을 넘긴다.
 */
package com.teamplemate.conversation.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.conversation.service.TaskRiskPolicy.Risk;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class TaskRiskPolicyTest {

    // 이유 문구는 판단 근거로 노출되므로 글자까지 고정한다.
    private static final String OVERDUE = "마감 지남";
    private static final String DUE_SOON = "마감 48시간 이내이며 진행률 50% 미만";
    private static final String MILESTONE_SOON = "마일스톤 72시간 이내";

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    // 마일스톤이 없는 경우에 쓰는 고정 "현재 시각".
    private static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");

    // 마일스톤 날짜 2026-12-17이 끝나는 시각(12-18 00:00 서울)의 정확히 72시간 전.
    private static final LocalDate DUE_ON = LocalDate.parse("2026-12-17");
    private static final Instant MILESTONE_72H = OffsetDateTime.parse("2026-12-15T00:00:00+09:00").toInstant();

    // 할 일 자체의 마감은 걸리지 않아 기본 점수가 0이 되는 충분히 먼 시각.
    private static final Instant FAR_DUE = Instant.parse("2026-12-30T00:00:00Z");

    private final TaskRiskPolicy policy = new TaskRiskPolicy();

    @Test
    @DisplayName("마감이 지난 할 일은 위험도 100이다")
    void 마감이_지나면_100점() {
        Risk risk = policy.evaluate(false, 80, NOW.minusSeconds(1), null, SEOUL, NOW);

        assertThat(risk.score()).isEqualTo(100);
        assertThat(risk.reasons()).containsExactly(OVERDUE);
        assertThat(risk.isRisky()).isTrue();
    }

    @Test
    @DisplayName("마감까지 정확히 48시간이고 진행률 49%이면 위험도 70이다")
    void 마감48시간_진행률49이면_70점() {
        Risk risk = policy.evaluate(false, 49, NOW.plus(Duration.ofHours(48)), null, SEOUL, NOW);

        assertThat(risk.score()).isEqualTo(70);
        assertThat(risk.reasons()).containsExactly(DUE_SOON);
        assertThat(risk.isRisky()).isTrue();
    }

    @Test
    @DisplayName("마감 시각과 현재 시각이 같으면 지남이 아니라 48시간 이내로 본다")
    void 마감시각이_현재와_같으면_70점() {
        Risk risk = policy.evaluate(false, 0, NOW, null, SEOUL, NOW);

        assertThat(risk.score()).isEqualTo(70);
        assertThat(risk.reasons()).containsExactly(DUE_SOON);
    }

    @Test
    @DisplayName("마감 48시간 이내라도 진행률이 50%면 위험하지 않다")
    void 마감48시간_진행률50이면_0점() {
        Risk risk = policy.evaluate(false, 50, NOW.plus(Duration.ofHours(48)), null, SEOUL, NOW);

        assertThat(risk.score()).isZero();
        assertThat(risk.reasons()).isEmpty();
        assertThat(risk.isRisky()).isFalse();
    }

    @Test
    @DisplayName("마감까지 48시간보다 1초라도 더 남으면 위험하지 않다")
    void 마감48시간_초과면_0점() {
        Instant dueAt = NOW.plus(Duration.ofHours(48)).plusSeconds(1);

        Risk risk = policy.evaluate(false, 0, dueAt, null, SEOUL, NOW);

        assertThat(risk.score()).isZero();
        assertThat(risk.reasons()).isEmpty();
        assertThat(risk.isRisky()).isFalse();
    }

    @Test
    @DisplayName("마일스톤이 72시간 이내여도 기본 점수가 없으면 위험하지 않다")
    void 마일스톤만으로는_0점() {
        // 마감이 먼 할 일에 마일스톤 날짜만 보고 팔로업 질문이 가는 것을 막는다.
        Risk risk = policy.evaluate(false, 0, FAR_DUE, DUE_ON, SEOUL, MILESTONE_72H);

        assertThat(risk.score()).isZero();
        assertThat(risk.reasons()).isEmpty();
        assertThat(risk.isRisky()).isFalse();
    }

    @Test
    @DisplayName("이미 지난 마일스톤도 기본 점수가 없으면 위험하지 않다")
    void 지난_마일스톤만으로는_0점() {
        Instant afterMilestone = OffsetDateTime.parse("2026-12-20T00:00:00+09:00").toInstant();

        Risk risk = policy.evaluate(false, 0, FAR_DUE, DUE_ON, SEOUL, afterMilestone);

        assertThat(risk.score()).isZero();
        assertThat(risk.reasons()).isEmpty();
    }

    @Test
    @DisplayName("마감이 지났고 마일스톤이 방 timezone 기준으로 정확히 72시간 남았으면 120점이다")
    void 마감지남과_마일스톤72시간은_120점() {
        // UTC로 날짜를 끊으면 81시간이 남아 100점이 되므로, 방 timezone을 쓰는지도 함께 확인된다.
        Risk risk = policy.evaluate(
                false, 0, MILESTONE_72H.minusSeconds(1), DUE_ON, SEOUL, MILESTONE_72H);

        assertThat(risk.score()).isEqualTo(120);
        assertThat(risk.reasons()).containsExactly(OVERDUE, MILESTONE_SOON);
    }

    @Test
    @DisplayName("마감이 지났고 마일스톤 날짜도 이미 지났으면 120점이다")
    void 마감지남과_지난_마일스톤은_120점() {
        // 남은 시간이 음수인 마일스톤을 "가깝지 않다"고 빼 버리는 구현을 막는다.
        Instant afterMilestone = OffsetDateTime.parse("2026-12-20T00:00:00+09:00").toInstant();

        Risk risk = policy.evaluate(false, 0, afterMilestone.minusSeconds(1), DUE_ON, SEOUL, afterMilestone);

        assertThat(risk.score()).isEqualTo(120);
        assertThat(risk.reasons()).containsExactly(OVERDUE, MILESTONE_SOON);
    }

    @Test
    @DisplayName("마감이 지났어도 마일스톤까지 72시간보다 1초 더 남으면 가중하지 않는다")
    void 마일스톤_72시간_초과면_가중없음() {
        Instant now = MILESTONE_72H.minusSeconds(1);

        Risk risk = policy.evaluate(false, 0, now.minusSeconds(1), DUE_ON, SEOUL, now);

        assertThat(risk.score()).isEqualTo(100);
        assertThat(risk.reasons()).containsExactly(OVERDUE);
    }

    @Test
    @DisplayName("마감 48시간 이내이며 진행률 50% 미만이고 마일스톤도 가까우면 90점이다")
    void 마감임박과_마일스톤은_90점() {
        Instant dueAt = MILESTONE_72H.plus(Duration.ofHours(48));

        Risk risk = policy.evaluate(false, 49, dueAt, DUE_ON, SEOUL, MILESTONE_72H);

        assertThat(risk.score()).isEqualTo(90);
        assertThat(risk.reasons()).containsExactly(DUE_SOON, MILESTONE_SOON);
    }

    @Test
    @DisplayName("종료된 할 일은 마감이 지나고 마일스톤이 가까워도 위험하지 않다")
    void 종료된_할일은_0점() {
        // 끝난 일에 팔로업 질문이 가는 것을 막는다.
        Risk risk = policy.evaluate(
                true, 0, MILESTONE_72H.minusSeconds(1), DUE_ON, SEOUL, MILESTONE_72H);

        assertThat(risk.score()).isZero();
        assertThat(risk.reasons()).isEmpty();
        assertThat(risk.isRisky()).isFalse();
    }
}
