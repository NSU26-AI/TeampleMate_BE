/*
 * 기간 몫 업무량 정책(이슈 #28). 할 일 하나가 "지금부터 until까지" 차지하는 분(minute)을 계산하는 순수 규칙이다.
 *
 * 누가 부르나: WorkloadService(A093 get_member_workload, A094 배분 점수의 업무량).
 * 무엇을 부르나: 아무것도 부르지 않는다. 현재 시각도 인자로 받으므로 같은 입력이면 같은 결과다.
 *
 * 왜 기간 몫인가: 마감이 한참 뒤인 큰 업무를 통째로 세면 지금 여유 있는 팀원이 배분에서 밀린다.
 * 반대로 기간 안에 마감이거나 이미 밀린 일은 남은 분량을 전부 센다.
 */
package com.teamplemate.task.service;

import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;

/** 상태가 없어 여러 스레드가 함께 써도 안전하다. */
public final class WorkloadPolicy {

    /** 셀 수 있는 마감이 모두 지났거나 없을 때 지금부터 세는 기간(A093·A094 공통). */
    public static final Duration DEFAULT_WINDOW = Duration.ofDays(7);

    /**
     * @param estimatedMinutes 할 일 전체의 추정 시간(분)
     * @param progressPercent  진행률(0~100)
     * @param dueAt            할 일 마감
     * @param now              방 기준 현재 시각
     * @param until            업무량을 셀 기간의 끝
     * @return 기간 몫(분, 올림)
     */
    public int minutesIn(int estimatedMinutes, int progressPercent, Instant dueAt, Instant now, Instant until) {
        // 남은 분량. 정수 나눗셈의 올림은 (값 + 99) / 100. long으로 계산해 곱셈이 넘치지 않게 한다
        int remaining = (int) (((long) estimatedMinutes * (100 - progressPercent) + 99) / 100);

        // 이미 밀린 일(dueAt <= now)은 until과 관계없이, 기간 안 마감(dueAt <= until)은 now와 관계없이 전부 센다
        if (!dueAt.isAfter(now) || !dueAt.isAfter(until)) {
            return remaining;
        }
        // 마감이 기간 뒤인데 기간 자체가 비어 있으면 이번 기간의 몫은 없다
        if (!until.isAfter(now)) {
            return 0;
        }
        // 남은 분량을 마감까지 고르게 나눈다고 보고 기간만큼만 센다(올림).
        // 분 * 나노초는 long을 넘을 수 있어 BigInteger로 계산한다
        BigInteger window = nanos(Duration.between(now, until));
        BigInteger total = nanos(Duration.between(now, dueAt));
        return BigInteger.valueOf(remaining).multiply(window)
                .add(total).subtract(BigInteger.ONE)
                .divide(total)
                .intValueExact();
    }

    private static BigInteger nanos(Duration duration) {
        return BigInteger.valueOf(duration.getSeconds())
                .multiply(BigInteger.valueOf(1_000_000_000L))
                .add(BigInteger.valueOf(duration.getNano()));
    }
}
