/*
 * 고충 배치 시각 계산. 방의 timezone으로 계산한다(CLAUDE.md 6절).
 *
 * 누가 부르나: NextCheckScheduler(다시 확인할 시각), ComplaintBatchService(지금 처리할 접수·승인의 기준 시각).
 * 무엇을 부르나: 아무것도 부르지 않는 순수 Java. 빈 등록은 ComplaintPolicyConfig.
 */
package com.teamplemate.complaint.service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;

/** 배치 시각 계산. */
public final class BatchTimePolicy {

    /**
     * @return base 이후(같은 시각 포함) 처음 오는 배치 시각
     */
    public Instant firstBatchAtOrAfter(Instant base, LocalTime batchTime, ZoneId zone) {
        LocalDate day = LocalDate.ofInstant(base, zone);
        Instant sameDay = day.atTime(batchTime).atZone(zone).toInstant();
        return sameDay.isBefore(base) ? day.plusDays(1).atTime(batchTime).atZone(zone).toInstant() : sameDay;
    }

    /**
     * 가장 최근에 지난 배치 시각. 배치는 이 시각까지 접수·승인된 것만 처리하므로, 그 뒤의 것은 다음 날로 넘어간다.
     *
     * @return now 이전(같은 시각 포함) 마지막 배치 시각
     */
    public Instant lastBatchAtOrBefore(Instant now, LocalTime batchTime, ZoneId zone) {
        LocalDate day = LocalDate.ofInstant(now, zone);
        Instant sameDay = day.atTime(batchTime).atZone(zone).toInstant();
        return sameDay.isAfter(now) ? day.minusDays(1).atTime(batchTime).atZone(zone).toInstant() : sameDay;
    }
}
