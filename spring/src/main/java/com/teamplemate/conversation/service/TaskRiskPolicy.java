/*
 * 할 일 위험도 정책(F-11). 에이전트는 위험한 할 일에만 질문하므로 "무엇이 위험한가"를 여기서 정한다.
 *
 * 누가 부르나: conversation 도메인의 위험 할 일 조회(도구 list_risky_tasks)가 할 일·마일스톤 값을 모아 호출한다.
 * 무엇을 부르나: 아무것도 부르지 않는다. DB, 스프링 컨테이너, 시스템 시계에 의존하지 않고,
 *              task 도메인의 enum 도 쓰지 않는다(종료 여부를 boolean 으로 받는다).
 *
 * 왜 Java 코드에 두나: 위험도는 LLM 이 아니라 Spring 이 계산한다(PRD 코드가 지키는 규칙, CLAUDE.md 7절).
 * 점수 값은 문서에 수식이 없어 2026-12-13에 사용자가 확정했다.
 */
package com.teamplemate.conversation.service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * 위험도 계산 객체. 필드가 없어(상태 없음) 여러 스레드가 함께 써도 안전하다.
 *
 * <p>점수: 마감 지남 100 / (지나지 않았고) 48시간 이내이며 진행률 50% 미만 70.
 * 이 기본 점수가 0보다 클 때만, 마일스톤이 72시간 이내면 +20 을 더한다.
 * 마일스톤만으로는 0점이며 위험하지 않다.
 */
public final class TaskRiskPolicy {

    // 할 일 마감에 대한 점수. 두 조건은 동시에 적용하지 않는다.
    private static final int OVERDUE_SCORE = 100;
    private static final int DUE_SOON_SCORE = 70;

    // 가까운 마일스톤에 걸린 할 일의 가중치(기획서 7단계). 이미 위험한 할 일의 순위를 올리는 값이다.
    private static final int MILESTONE_SCORE = 20;

    // "마감이 가깝다"고 보는 남은 시간과 진행률 기준.
    private static final Duration DUE_SOON_WINDOW = Duration.ofHours(48);
    private static final int LOW_PROGRESS_PERCENT = 50;

    // "마일스톤이 가깝다"고 보는 남은 시간.
    private static final Duration MILESTONE_WINDOW = Duration.ofHours(72);

    // 판단 근거로 그대로 보여 주는 문구.
    private static final String OVERDUE_REASON = "마감 지남";
    private static final String DUE_SOON_REASON = "마감 48시간 이내이며 진행률 50% 미만";
    private static final String MILESTONE_REASON = "마일스톤 72시간 이내";

    /**
     * 위험도 계산 결과. (record 는 생성자와 조회 메서드가 자동으로 생기는 불변 값 객체다.)
     *
     * @param score   위험도 점수. 0 이면 위험하지 않다
     * @param reasons 점수를 더한 이유 목록. 점수가 0 이면 빈 목록
     */
    public record Risk(int score, List<String> reasons) {

        public Risk {
            // 받은 목록을 복사해, 만든 뒤에 바깥에서 이유를 바꾸지 못하게 한다.
            reasons = List.copyOf(reasons);
        }

        /** @return 질문 대상으로 볼 만큼 위험하면(점수가 0보다 크면) true */
        public boolean isRisky() {
            return score > 0;
        }
    }

    /**
     * 할 일 하나의 위험도를 계산한다.
     *
     * @param closed          끝난 할 일(DONE 또는 CANCELLED)인지 여부
     * @param progressPercent 체크리스트 진행률(0~100)
     * @param dueAt           할 일 마감 시각
     * @param milestoneDueOn  연결된 마일스톤의 마감 날짜(방 현지 날짜). 마일스톤이 없으면 null
     * @param roomZone        방의 timezone. 마일스톤 날짜가 언제 끝나는지 정할 때 쓴다
     * @param now             현재 시각(방 기준 시각. 호출자가 넘긴다)
     * @return 점수와 이유. 끝난 할 일은 0점과 빈 이유 목록
     */
    public Risk evaluate(
            boolean closed,
            int progressPercent,
            Instant dueAt,
            LocalDate milestoneDueOn,
            ZoneId roomZone,
            Instant now) {
        // 끝난 일에는 팔로업 질문이 가지 않아야 하므로 다른 조건을 보지 않는다.
        if (closed) {
            return new Risk(0, List.of());
        }

        int score = 0;
        List<String> reasons = new ArrayList<>();

        // 1) 할 일 자체의 마감. 지연 정의(TaskProgressPolicy.isOverdue)와 같이, 마감 시각과 같으면 아직 지남이 아니다.
        if (dueAt.isBefore(now)) {
            score += OVERDUE_SCORE;
            reasons.add(OVERDUE_REASON);
        } else if (Duration.between(now, dueAt).compareTo(DUE_SOON_WINDOW) <= 0
                && progressPercent < LOW_PROGRESS_PERCENT) {
            score += DUE_SOON_SCORE;
            reasons.add(DUE_SOON_REASON);
        }

        // 2) 마일스톤 가중치. 1)에서 위험하다고 본 할 일에만 더한다(2026-12-13 사용자 확정).
        //    마일스톤 날짜만 가깝고 할 일 자체는 문제없으면 질문하지 않는다.
        //    날짜만 있으므로 방 timezone 으로 그날이 끝나는 시각(다음 날 00:00)을 마감으로 본다.
        //    이미 지난 마일스톤은 남은 시간이 음수라 72시간 이하에 포함된다.
        if (score > 0 && milestoneDueOn != null) {
            Instant milestoneEnd = milestoneDueOn.plusDays(1).atStartOfDay(roomZone).toInstant();
            if (Duration.between(now, milestoneEnd).compareTo(MILESTONE_WINDOW) <= 0) {
                score += MILESTONE_SCORE;
                reasons.add(MILESTONE_REASON);
            }
        }

        return new Risk(score, reasons);
    }
}
