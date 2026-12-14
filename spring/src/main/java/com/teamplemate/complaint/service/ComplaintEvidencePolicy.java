/*
 * 고충의 "확인된 근거"가 되는 기준(이슈 #30, 사용자 승인 2026-12-14). 판정은 LLM이 아니라 코드가 한다(CLAUDE.md 7절).
 *
 * 누가 부르나: ComplaintEvidenceService.
 * 무엇을 부르나: 아무것도 부르지 않는 순수 Java라 DB 없이 단위 테스트한다. 빈 등록은 ComplaintPolicyConfig.
 */
package com.teamplemate.complaint.service;

import java.util.List;

/** 근거 기준. 필드가 없어 여러 스레드가 함께 써도 안전하다. */
public final class ComplaintEvidencePolicy {

    // 한 번은 우연일 수 있어 두 번부터 근거로 본다
    private static final int MIN_COUNT = 2;

    /** 지각, 지연, 답 없는 질문처럼 횟수로 세는 근거가 충분한지. */
    public boolean enoughCount(int count) {
        return count >= MIN_COUNT;
    }

    /**
     * 업무가 한 사람에게 쏠렸는지.
     *
     * @param assignedMinutes 팀원별 남은 업무량(분). 업무가 없는 팀원도 0으로 넣는다
     * @return 팀원이 2명 이상이고 평균이 0보다 크며 최댓값이 평균의 1.5배 이상이면 true
     */
    public boolean enoughImbalance(List<Integer> assignedMinutes) {
        long total = assignedMinutes.stream().mapToLong(Integer::longValue).sum();
        if (assignedMinutes.size() < 2 || total <= 0) {
            return false;
        }
        long max = assignedMinutes.stream().mapToLong(Integer::longValue).max().orElse(0);
        // max >= (total / 인원) * 1.5 를 정수로만 비교한다. 나눗셈의 반올림으로 경계가 흔들리지 않게 한다
        return max * assignedMinutes.size() * 2 >= total * 3;
    }
}
