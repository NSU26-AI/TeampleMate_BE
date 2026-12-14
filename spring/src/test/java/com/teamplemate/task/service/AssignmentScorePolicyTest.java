/*
 * AssignmentScorePolicy(배분 점수 정책, F-10)의 단위 테스트.
 *
 * 무엇을 검증하나: 할 일의 담당 후보를 점수순으로 줄 세우는 순수 계산 규칙.
 * CLAUDE.md 7절에 따라 배분 점수는 LLM이 아니라 Spring 코드가 계산하므로,
 * DB나 스프링 컨테이너 없이 객체를 직접 만들어 계산 결과를 고정한다.
 *
 * 점수 = 일치 스킬 수 * 5 + 반영 가용 분 / 60.0 - 업무 분 / 60.0
 * 시험 주간이면 가용 시간을 절반으로 본다.
 */
package com.teamplemate.task.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.within;

import com.teamplemate.task.service.AssignmentScorePolicy.Candidate;
import com.teamplemate.task.service.AssignmentScorePolicy.Ranked;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AssignmentScorePolicyTest {

    // 부동소수점 점수를 비교할 때 허용하는 오차. 분 단위 계산에서 생기는 반올림 오차만 흡수한다.
    private static final double TOLERANCE = 1e-9;

    // 상태가 없는 순수 계산 객체라서 테스트끼리 영향을 주지 않는다.
    private final AssignmentScorePolicy policy = new AssignmentScorePolicy();

    @Test
    @DisplayName("점수는 일치 스킬 5점 + 가용 시간 - 업무량으로 계산한다")
    void 점수는_일치스킬5점_가용시간_업무량으로_계산한다() {
        // 요구 스킬 2개 중 1개만 일치한다. 5 + 540/60 - 120/60 = 12.0
        Candidate candidate = new Candidate(1L, Set.of("java", "design"), 540, 120, false, false);

        List<Ranked> result = policy.rank(Set.of("java", "ppt"), List.of(candidate), Set.of());

        assertThat(result).hasSize(1);
        Ranked ranked = result.get(0);
        assertThat(ranked.memberId()).isEqualTo(1L);
        assertThat(ranked.score()).isCloseTo(12.0, within(TOLERANCE));
        // 점수의 근거를 나중에 설명할 수 있도록 입력값과 규칙 버전도 함께 남아야 한다.
        assertThat(ranked.ruleVersion()).isEqualTo("assign-v2");
        assertThat(ranked.skillMatch()).isEqualTo(1);
        assertThat(ranked.availableMinutes()).isEqualTo(540);
        assertThat(ranked.assignedMinutes()).isEqualTo(120);
        assertThat(ranked.volunteered()).isFalse();
    }

    @Test
    @DisplayName("시험 주간은 가용 시간을 절반으로 본다")
    void 시험주간은_가용시간을_절반으로_본다() {
        // 홀수 분(541)을 써서 두 값이 서로 다르게 처리되는지 확인한다.
        // 저장 필드는 정수 나눗셈(270), 점수는 버림 없이 541/120.0 이어야 한다.
        Candidate candidate = new Candidate(1L, Set.of(), 541, 0, true, false);

        List<Ranked> result = policy.rank(Set.of(), List.of(candidate), Set.of());

        assertThat(result).hasSize(1);
        assertThat(result.get(0).score()).isCloseTo(541 / 120.0, within(TOLERANCE));
        assertThat(result.get(0).availableMinutes()).isEqualTo(270);
    }

    @Test
    @DisplayName("자원자는 점수가 낮아도 먼저 온다")
    void 자원자는_점수가_낮아도_먼저_온다() {
        // 1번은 점수가 훨씬 높지만 자원하지 않았고, 2번은 점수가 낮지만 자원했다.
        Candidate highScore = new Candidate(1L, Set.of("java"), 600, 0, false, false);
        Candidate volunteer = new Candidate(2L, Set.of(), 60, 300, false, true);

        List<Ranked> result = policy.rank(Set.of("java"), List.of(highScore, volunteer), Set.of());

        assertThat(result).extracting(Ranked::memberId).containsExactly(2L, 1L);
        // 순서만 앞당기고 점수 자체를 부풀리지는 않는다.
        assertThat(result.get(0).score()).isLessThan(result.get(1).score());
        assertThat(result.get(0).volunteered()).isTrue();
    }

    @Test
    @DisplayName("거절한 사람은 제외하고 다음 순위를 준다")
    void 거절한_사람은_제외하고_다음_순위를_준다() {
        // 점수순은 1 > 2 > 3 이다. 1번이 거절하면 2번이 맨 앞으로 와야 한다.
        Candidate first = new Candidate(1L, Set.of(), 600, 0, false, false);
        Candidate second = new Candidate(2L, Set.of(), 300, 0, false, false);
        Candidate third = new Candidate(3L, Set.of(), 60, 0, false, false);

        List<Ranked> result = policy.rank(Set.of(), List.of(third, first, second), Set.of(1L));

        assertThat(result).extracting(Ranked::memberId).containsExactly(2L, 3L);
    }

    @Test
    @DisplayName("동점이면 memberId 오름차순이며 입력 순서에 영향받지 않는다")
    void 동점이면_memberId_오름차순() {
        // 시연 재현성(CLAUDE.md 7절): 같은 상황이면 입력 순서와 무관하게 같은 결과가 나와야 한다.
        Candidate one = new Candidate(1L, Set.of(), 300, 60, false, false);
        Candidate two = new Candidate(2L, Set.of(), 300, 60, false, false);
        Candidate three = new Candidate(3L, Set.of(), 300, 60, false, false);

        List<Ranked> forward = policy.rank(Set.of(), List.of(one, two, three), Set.of());
        List<Ranked> backward = policy.rank(Set.of(), List.of(three, two, one), Set.of());

        assertThat(forward).extracting(Ranked::memberId).containsExactly(1L, 2L, 3L);
        assertThat(backward).extracting(Ranked::memberId).containsExactly(1L, 2L, 3L);
    }

    @Test
    @DisplayName("분 구성이 달라도 점수가 같으면 동점으로 보고 memberId 오름차순이다")
    void 부동소수점_오차로_동점이_깨지지_않는다() {
        // 80분 - 10분 과 70분 - 0분은 같은 점수다. 항마다 60.0 으로 나눠 더하면
        // 끝자리 오차로 2번이 앞서게 되므로, 그런 계산 방식을 막는다.
        Candidate one = new Candidate(1L, Set.of(), 80, 10, false, false);
        Candidate two = new Candidate(2L, Set.of(), 70, 0, false, false);

        List<Ranked> result = policy.rank(Set.of(), List.of(two, one), Set.of());

        assertThat(result).extracting(Ranked::memberId).containsExactly(1L, 2L);
        assertThat(result.get(0).score()).isEqualTo(result.get(1).score());
    }

    @Test
    @DisplayName("자원하지 않은 후보는 점수가 높은 순서다")
    void 점수가_높은_순서로_정렬한다() {
        // memberId 순서와 점수 순서를 반대로 두어, memberId 정렬만으로는 통과할 수 없게 한다.
        Candidate low = new Candidate(1L, Set.of(), 60, 0, false, false);
        Candidate middle = new Candidate(2L, Set.of(), 300, 0, false, false);
        Candidate high = new Candidate(3L, Set.of(), 600, 0, false, false);

        List<Ranked> result = policy.rank(Set.of(), List.of(low, middle, high), Set.of());

        assertThat(result).extracting(Ranked::memberId).containsExactly(3L, 2L, 1L);
    }

    @Test
    @DisplayName("자원자끼리도 점수가 높은 순서다")
    void 자원자끼리는_점수순이다() {
        // 비자원자(3번)의 점수가 가장 높아도 자원자 뒤에 오고, 자원자 두 명은 점수순이어야 한다.
        Candidate lowVolunteer = new Candidate(1L, Set.of(), 60, 0, false, true);
        Candidate highVolunteer = new Candidate(2L, Set.of(), 300, 0, false, true);
        Candidate nonVolunteer = new Candidate(3L, Set.of(), 600, 0, false, false);

        List<Ranked> result =
                policy.rank(Set.of(), List.of(lowVolunteer, nonVolunteer, highVolunteer), Set.of());

        assertThat(result).extracting(Ranked::memberId).containsExactly(2L, 1L, 3L);
    }

    @Test
    @DisplayName("후보의 스킬이 null 이거나 분이 음수면 만들 수 없다")
    void 잘못된_후보값은_거절한다() {
        // 잘못된 입력이 점수 계산까지 흘러가 엉뚱한 순위를 만드는 것을 막는다.
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Candidate(1L, null, 0, 0, false, false));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Candidate(1L, Set.of(), -1, 0, false, false));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Candidate(1L, Set.of(), 0, -1, false, false));
    }

    @Test
    @DisplayName("후보의 스킬은 생성 뒤에 바뀌지 않는다")
    void 스킬은_복사해서_보관한다() {
        // 호출자가 넘긴 Set 을 나중에 고쳐도 후보 값은 그대로여야 한다.
        Set<String> source = new HashSet<>(Set.of("java"));
        Candidate candidate = new Candidate(1L, source, 0, 0, false, false);

        source.add("ppt");

        assertThat(candidate.skills()).containsExactly("java");
    }

    @Test
    @DisplayName("후보 전원이 거절했으면 빈 목록을 돌려준다")
    void 전원_거절이면_빈_목록() {
        // 거절한 사람에게 다시 배정되는 일이 없어야 하며, 예외가 아니라 빈 목록이어야 한다.
        Candidate one = new Candidate(1L, Set.of(), 300, 0, false, false);
        // 자원 표시가 있어도 거절 목록에 있으면 제외한다.
        Candidate two = new Candidate(2L, Set.of(), 300, 0, false, true);

        List<Ranked> result = policy.rank(Set.of(), List.of(one, two), Set.of(1L, 2L));

        assertThat(result).isEmpty();
    }
}
