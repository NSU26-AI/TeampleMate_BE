/*
 * 배분 점수 정책(F-10). 할 일 하나를 맡을 담당 후보를 점수순으로 줄 세우는 순수 계산 규칙이다.
 *
 * 누가 부르나: task 도메인의 배분 유스케이스(담당 제안, 재배분)가 후보 정보를 모아 넘겨 호출한다.
 * 무엇을 부르나: 아무것도 부르지 않는다. DB, 스프링 컨테이너, 현재 시각에 의존하지 않으므로
 *              같은 입력이면 항상 같은 결과가 나온다(시연 재현성, CLAUDE.md 7절).
 *
 * 왜 Java 코드에 두나: "무엇을 할지는 에이전트가 정하고, 계산과 규칙은 Spring 코드가 지킨다"
 * (CLAUDE.md 3절, 7절). LLM이 낸 숫자는 배분 점수로 쓰지도 저장하지도 않는다.
 */
package com.teamplemate.task.service;

import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * 담당 후보 순위를 계산하는 정책 객체. 필드가 없어(상태 없음) 여러 스레드가 함께 써도 안전하다.
 *
 * <p>점수 = 일치 스킬 수 * 5 + 반영 가용 분 / 60.0 - 업무 분 / 60.0.
 * 즉 "할 줄 앎 + 남은 가용 시간(시간 단위) - 현재 업무량(시간 단위)"이다.
 * 시험 주간인 사람은 가용 시간을 절반으로 본다.
 */
public final class AssignmentScorePolicy {

    // 점수 계산 규칙의 버전. 나중에 가중치를 바꿔도 과거 제안이 어떤 규칙으로 계산됐는지 알 수 있게 결과에 남긴다.
    private static final String RULE_VERSION = "assign-v2";

    // 점수는 오차 없이 비교할 수 있도록 "1점 = 120단위"인 정수로 합산한 뒤 마지막에 한 번만 나눈다.
    // 항마다 60.0 으로 나눠 더하면 같은 점수여야 할 두 후보가 끝자리 오차로 다른 값이 되어 동점 규칙이 깨진다.
    // 1분 = 2단위(1/60점)이고, 시험 주간의 가용 1분은 절반이라 1단위(1/120점)다.
    private static final long UNITS_PER_SCORE = 120;

    // 요구 스킬 1개가 일치할 때 더하는 단위(5점). 가용 시간 5시간과 같은 무게다.
    private static final long UNITS_PER_SKILL = 5 * UNITS_PER_SCORE;

    // 1분을 나타내는 단위.
    private static final long UNITS_PER_MINUTE = 2;

    // 시험 주간에 가용 시간을 나누는 값(절반).
    private static final int EXAM_WEEK_DIVISOR = 2;

    /**
     * 계산에 필요한 담당 후보 한 명의 정보. (record 는 생성자와 조회 메서드가 자동으로 생기는 불변 값 객체다.)
     *
     * @param memberId         팀원 ID
     * @param skills           팀원이 할 줄 아는 스킬
     * @param availableMinutes 남은 가용 시간(분). 시험 주간을 반영하기 전의 원래 값
     * @param assignedMinutes  이미 맡고 있는 업무량(분)
     * @param examWeek         시험 주간 여부
     * @param volunteered      이 할 일에 스스로 자원했는지 여부
     * @throws IllegalArgumentException skills 가 null 이거나 분 값이 음수일 때
     */
    public record Candidate(
            long memberId,
            Set<String> skills,
            int availableMinutes,
            int assignedMinutes,
            boolean examWeek,
            boolean volunteered) {

        // compact constructor: record 의 필드가 채워지기 직전에 실행되는 검증 자리다(spring.md "값 객체는 생성자에서 검증").
        public Candidate {
            if (skills == null) {
                throw new IllegalArgumentException("skills 는 null 일 수 없습니다. 스킬이 없으면 빈 Set 을 넘깁니다.");
            }
            if (availableMinutes < 0 || assignedMinutes < 0) {
                throw new IllegalArgumentException("가용 분과 업무 분은 음수일 수 없습니다.");
            }
            // 호출자가 원본 Set 을 나중에 바꿔도 영향이 없도록 읽기 전용 복사본을 보관한다.
            skills = Set.copyOf(skills);
        }
    }

    /**
     * 순위가 매겨진 후보 한 명. 점수뿐 아니라 근거 값도 함께 담아 "왜 이 순서인지"를 설명할 수 있게 한다.
     *
     * @param memberId         팀원 ID
     * @param score            배분 점수
     * @param ruleVersion      점수를 계산한 규칙 버전
     * @param skillMatch       요구 스킬 중 일치한 개수
     * @param availableMinutes 시험 주간을 반영한 가용 시간(분). 홀수 분의 절반은 정수로 버림한다
     * @param assignedMinutes  이미 맡고 있는 업무량(분)
     * @param volunteered      자원 여부
     */
    public record Ranked(
            long memberId,
            double score,
            String ruleVersion,
            int skillMatch,
            int availableMinutes,
            int assignedMinutes,
            boolean volunteered) {
    }

    /**
     * 담당 후보를 순위대로 돌려준다.
     *
     * <p>정렬 순서: (1) 자원한 사람 먼저, (2) 점수 높은 순, (3) memberId 오름차순.
     *
     * @param requiredSkills    할 일이 요구하는 스킬. 없으면 빈 Set
     * @param candidates        담당 후보 목록. 입력 순서는 결과에 영향을 주지 않는다
     * @param rejectedMemberIds 이미 거절해서 다시 제안하면 안 되는 팀원 ID
     * @return 순위대로 정렬한 읽기 전용 목록. 남는 후보가 없으면 예외 없이 빈 목록
     */
    public List<Ranked> rank(Set<String> requiredSkills, List<Candidate> candidates, Set<Long> rejectedMemberIds) {
        // 자원 여부는 점수에 더하지 않고 정렬의 첫 번째 기준으로만 쓴다. 점수 자체를 부풀리지 않기 위해서다.
        // 마지막 기준인 memberId 는 동점일 때도 결과가 흔들리지 않게 하는 장치다.
        Comparator<Ranked> order = Comparator.comparing(Ranked::volunteered).reversed()
                .thenComparing(Comparator.comparingDouble(Ranked::score).reversed())
                .thenComparingLong(Ranked::memberId);

        return candidates.stream()
                // 거절한 사람은 자원 표시가 있어도 제외한다. 남은 사람 중 다음 순위가 자연히 맨 앞이 된다.
                .filter(candidate -> !rejectedMemberIds.contains(candidate.memberId()))
                .map(candidate -> score(requiredSkills, candidate))
                .sorted(order)
                .toList();
    }

    /**
     * 화면과 기록에 남기는 가용 시간. 시험 주간이면 절반(버림)이다. A093 업무량 응답도 같은 규칙을 쓴다.
     */
    static int reflectedMinutes(int availableMinutes, boolean examWeek) {
        return examWeek ? availableMinutes / EXAM_WEEK_DIVISOR : availableMinutes;
    }

    /**
     * 후보 한 명의 점수를 계산한다.
     *
     * @param requiredSkills 할 일이 요구하는 스킬
     * @param candidate      계산 대상 후보
     * @return 점수와 근거 값을 담은 결과
     */
    private Ranked score(Set<String> requiredSkills, Candidate candidate) {
        // 요구 스킬 중 후보가 가진 것의 개수. 요구하지 않는 스킬을 많이 가져도 점수는 오르지 않는다.
        int skillMatch = (int) requiredSkills.stream()
                .filter(candidate.skills()::contains)
                .count();

        // 결과에 남기는 가용 분은 정수다(541분의 절반은 270분).
        int reflectedMinutes = reflectedMinutes(candidate.availableMinutes(), candidate.examWeek());

        // 점수에는 버림 전 값을 쓴다. 시험 주간이면 분당 1단위만 더해 반 분도 잃지 않는다.
        // long 으로 계산해 큰 분 값에서도 int 범위를 넘지 않게 한다.
        long availableUnits = candidate.examWeek()
                ? candidate.availableMinutes()
                : candidate.availableMinutes() * UNITS_PER_MINUTE;

        long units = skillMatch * UNITS_PER_SKILL
                + availableUnits
                - candidate.assignedMinutes() * UNITS_PER_MINUTE;

        double score = units / (double) UNITS_PER_SCORE;

        return new Ranked(
                candidate.memberId(),
                score,
                RULE_VERSION,
                skillMatch,
                reflectedMinutes,
                candidate.assignedMinutes(),
                candidate.volunteered());
    }
}
