/*
 * 할 일 진행률·상태·지연 정책(F-10). 체크리스트 단계 수와 마감 시각으로 값을 정하는 순수 계산 규칙이다.
 *
 * 누가 부르나: task 도메인의 유스케이스(단계 체크, 할 일 조회)가 단계 수와 시각을 넘겨 호출한다.
 * 무엇을 부르나: TaskStatus 만 쓴다. DB, 스프링 컨테이너, 시스템 시계에 의존하지 않는다.
 *              "현재 시각"은 호출자가 넘기므로 데모 시간 이동(F-17)과 테스트에서 그대로 조절할 수 있다.
 *
 * 왜 Java 코드에 두나: 진행률과 상태는 LLM이나 사용자가 직접 넣는 값이 아니라 Spring 이 계산한다
 * (PRD F-10, CLAUDE.md 7절).
 */
package com.teamplemate.task.service;

import com.teamplemate.task.entity.TaskStatus;
import java.time.Instant;

/** 진행률·상태·지연 계산 객체. 필드가 없어(상태 없음) 여러 스레드가 함께 써도 안전하다. */
public final class TaskProgressPolicy {

    // 진행률을 백분율로 바꾸는 값.
    private static final int FULL_PERCENT = 100;

    /**
     * 체크한 단계 수로 진행률(%)을 계산한다.
     *
     * @param completed 체크한 단계 수 (0 이상 total 이하)
     * @param total     전체 단계 수 (1 이상. 체크리스트는 최소 1개다)
     * @return 0~100 의 정수. 나누어 떨어지지 않으면 버린다(2/3 은 66)
     * @throws IllegalArgumentException 단계 수가 위 범위를 벗어난 경우
     */
    public int progressPercent(int completed, int total) {
        // 0으로 나누거나 100%를 넘는 값이 만들어지지 않게 먼저 막는다.
        if (total < 1 || completed < 0 || completed > total) {
            throw new IllegalArgumentException(
                    "단계 수가 올바르지 않습니다: completed=" + completed + ", total=" + total);
        }
        // 곱셈을 먼저 해야 정수 나눗셈에서 0이 되지 않는다. 올림·반올림을 하지 않으므로
        // 전부 체크하기 전에는 100%로 보이지 않는다.
        return completed * FULL_PERCENT / total;
    }

    /**
     * 체크한 단계 수로 상태를 정한다. 0개면 TODO, 일부면 IN_PROGRESS, 전부면 DONE(ERD 상태 전이).
     * CANCELLED 는 단계 수와 무관한 별도 동작이라 여기서 나오지 않는다.
     *
     * @param completed 체크한 단계 수
     * @param total     전체 단계 수
     * @return 계산한 상태
     * @throws IllegalArgumentException 단계 수가 progressPercent 의 허용 범위를 벗어난 경우
     */
    public TaskStatus status(int completed, int total) {
        // 입력 검증을 한곳에서 하려고 progressPercent 를 먼저 거친다.
        int percent = progressPercent(completed, total);
        // 비율이 아주 작으면 percent 가 0으로 버려질 수 있으므로 TODO 판정은 완료 개수로 한다.
        if (completed == 0) {
            return TaskStatus.TODO;
        }
        return percent == FULL_PERCENT ? TaskStatus.DONE : TaskStatus.IN_PROGRESS;
    }

    /**
     * 할 일이 지연인지 판정한다. 지연은 저장하지 않는 파생 값이다.
     *
     * @param closed 끝난 할 일(DONE 또는 CANCELLED)인지 여부
     * @param dueAt  마감 시각
     * @param now    현재 시각(방 기준 시각. 호출자가 넘긴다)
     * @return 끝나지 않았고 마감이 현재보다 앞이면 true. 마감 시각과 같으면 아직 지연이 아니다
     */
    public boolean isOverdue(boolean closed, Instant dueAt, Instant now) {
        return !closed && dueAt.isBefore(now);
    }
}
