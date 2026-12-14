/*
 * 데모 시간 이동의 "정거장" 계산(A089, PRD F-17). 순수 Java라 DB 없이 단위 테스트한다.
 *
 * 누가 부르나: DemoAdvanceService.
 * 정거장 = 시각을 며칠 한 번에 옮길 때, 그 사이에 있었을 법한 방 현지 시간대 기준 매일 고충 처리 시각.
 * 구간은 (from, to]다. 시작은 이미 지난 시각이라 제외하고, 목표 시각 정각은 건너뛰지 않도록 포함한다.
 */
package com.teamplemate.agentrun.service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

public final class DemoStops {

    private DemoStops() {
    }

    /**
     * @param from      옮기기 전 방 시각(제외)
     * @param to        목표 방 시각(포함)
     * @param batchTime 방 현지의 고충 처리 시각
     * @param zone      방 시간대(UTC 기준이 아니라 현지 날짜로 하루를 나눈다)
     * @return (from, to] 안의 정거장, 오름차순. 구간이 비면 빈 목록
     */
    public static List<Instant> between(Instant from, Instant to, LocalTime batchTime, ZoneId zone) {
        List<Instant> stops = new ArrayList<>();
        // 현지 날짜를 하루씩 훑는다. from 날짜부터 to 날짜까지면 경계의 모든 후보를 덮는다
        LocalDate last = LocalDate.ofInstant(to, zone);
        for (LocalDate day = LocalDate.ofInstant(from, zone); !day.isAfter(last); day = day.plusDays(1)) {
            Instant stop = day.atTime(batchTime).atZone(zone).toInstant();
            if (stop.isAfter(from) && !stop.isAfter(to)) {
                stops.add(stop);
            }
        }
        return stops;
    }
}
