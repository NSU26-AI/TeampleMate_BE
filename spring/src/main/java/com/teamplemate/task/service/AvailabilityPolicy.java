/*
 * 가용 시간 계산 규칙. "이 사람이 지금부터 마감까지 쓸 수 있는 시간이 몇 분인가"를 구한다.
 *
 * 누가 부르나: task/port의 RoomAssigneeCandidateAdapter(AssigneeCandidatePort 구현).
 * 무엇을 부르나: 없다. DB도 시계도 모르는 순수 계산이라 단위 테스트로 고정한다(CLAUDE.md 5절).
 *
 * 규칙(사용자 결정 A, 2026-12-15): 하루의 쓸 수 있는 시간은 방 시간대 기준 09:00~22:00(780분)이다.
 * 거기서 바쁜 구간(수업 등)과 겹치는 만큼을 뺀다. 24시간으로 세면 잠자는 시간까지 가용으로 잡혀
 * 모든 사람의 배분 점수가 부풀기 때문이다. 시험 주간 절반 처리는 여기서 하지 않는다(B의 점수 정책이 한 번만 한다).
 * 계산은 Spring 코드가 하고 LLM 숫자는 쓰지 않는다(CLAUDE.md 7절).
 */
package com.teamplemate.task.service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public final class AvailabilityPolicy {

    /** 하루 가용 창의 시작. 방 현지 시각이다. */
    static final LocalTime WINDOW_START = LocalTime.of(9, 0);
    /** 하루 가용 창의 끝(포함하지 않음). 방 현지 시각이다. */
    static final LocalTime WINDOW_END = LocalTime.of(22, 0);
    /** 한 번에 세는 최대 기간. 바쁨 조회(A030)의 최대 구간(366일)과 같게 맞춘다. */
    static final Duration MAX_RANGE = Duration.ofDays(366);

    private AvailabilityPolicy() {
    }

    /** 바쁜 구간 하나. 시작 포함, 끝 제외다. */
    public record Busy(Instant start, Instant end) {
    }

    /**
     * @param from  세기 시작하는 시각(보통 방 기준의 지금)
     * @param until 세기를 끝내는 시각(할 일 마감 등). from 이전이거나 같으면 0을 돌려준다
     * @param zone  방 시간대. "하루"의 경계와 09:00/22:00의 기준이다
     * @param busy  이 사람의 바쁜 구간. 서로 겹쳐도 되고 순서도 상관없다
     * @return 가용 분. 시험 주간 처리 전의 값이다
     */
    public static int availableMinutes(Instant from, Instant until, ZoneId zone, List<Busy> busy) {
        if (!until.isAfter(from)) {
            return 0;
        }
        // 너무 먼 마감은 잘라서 센다. 날마다 한 번씩 도는 반복문이라 상한이 없으면 아주 긴 계산이 된다
        Instant end = until.isAfter(from.plus(MAX_RANGE)) ? from.plus(MAX_RANGE) : until;

        long total = 0;
        LocalDate day = from.atZone(zone).toLocalDate();
        LocalDate lastDay = end.atZone(zone).toLocalDate();
        for (; !day.isAfter(lastDay); day = day.plusDays(1)) {
            // 그날의 창을 [from, end]로 잘라 낸다. atZone이라 서머타임이 있는 시간대도 맞게 계산된다
            Instant windowStart = max(day.atTime(WINDOW_START).atZone(zone).toInstant(), from);
            Instant windowEnd = min(day.atTime(WINDOW_END).atZone(zone).toInstant(), end);
            if (!windowEnd.isAfter(windowStart)) {
                continue;
            }
            total += Duration.between(windowStart, windowEnd).toMinutes()
                    - busyMinutesWithin(busy, windowStart, windowEnd);
        }
        return (int) total;
    }

    /** [windowStart, windowEnd) 안에서 바쁜 구간의 합집합 길이(분). 겹친 구간을 합쳐서 두 번 세지 않는다. */
    private static long busyMinutesWithin(List<Busy> busy, Instant windowStart, Instant windowEnd) {
        // 창과 겹치는 부분만 잘라 모은다
        List<Busy> clipped = new ArrayList<>();
        for (Busy slot : busy) {
            Instant start = max(slot.start(), windowStart);
            Instant end = min(slot.end(), windowEnd);
            if (end.isAfter(start)) {
                clipped.add(new Busy(start, end));
            }
        }
        clipped.sort(Comparator.comparing(Busy::start));

        // 시작 순으로 훑으며 겹치면 끝을 늘려 하나로 합친다
        long minutes = 0;
        Instant curStart = null;
        Instant curEnd = null;
        for (Busy slot : clipped) {
            if (curStart == null) {
                curStart = slot.start();
                curEnd = slot.end();
            } else if (!slot.start().isAfter(curEnd)) {
                curEnd = max(curEnd, slot.end());
            } else {
                minutes += Duration.between(curStart, curEnd).toMinutes();
                curStart = slot.start();
                curEnd = slot.end();
            }
        }
        if (curStart != null) {
            minutes += Duration.between(curStart, curEnd).toMinutes();
        }
        return minutes;
    }

    private static Instant max(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }
}
