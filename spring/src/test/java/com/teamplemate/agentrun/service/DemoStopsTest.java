/*
 * 데모 시간 이동의 "정거장" 계산(DemoStops)의 수용 기준을 고정하는 단위 테스트(이슈 #64 작업 2).
 * 대상: DemoStops.between(from, to, batchTime, zone) (순수 Java, DB·Spring 없음).
 * 기준: API A089 "경과 트리거를 시간순 실행", PRD F-17 "그 사이 트리거가 순서대로 실행된다",
 *       계획 2026-12-15-demo-advance.md 설계 "정거장 = (옮기기 전 roomNow, 목표] 사이의 방 시간대 기준 매일 고충 처리 시각".
 *
 * 정거장은 시각을 하루씩 압축해 건너갈 때 "그 사이에 있었을 법한 매일 고충 처리 시각"이다.
 * 구간은 시작 제외, 끝 포함인 (from, to]다. 이미 지난 시각은 다시 실행하지 않고, 목표 시각 정각은 건너뛰지 않는다.
 *
 * DemoStops 구현 뒤에는 아래 단언들이 구간 경계를 검증한다.
 */
package com.teamplemate.agentrun.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DemoStopsTest {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final LocalTime BATCH = LocalTime.of(21, 0);

    // 서울 현지 시각 문자열을 Instant로 바꾼다. 예: "2026-12-14T21:00:00"
    private static Instant seoul(String local) {
        return java.time.LocalDateTime.parse(local).atZone(SEOUL).toInstant();
    }

    @Test
    @DisplayName("3일 이동: 현재 12-14 10:00 -> 목표 12-17 10:00이면 12-14, 12-15, 12-16의 21:00 세 곳이 오름차순으로 나온다")
    void 사흘_이동은_정거장_세_곳() {
        Instant from = seoul("2026-12-14T10:00:00");

        List<Instant> stops = DemoStops.between(from, from.plusSeconds(3 * 86400L), BATCH, SEOUL);

        assertThat(stops).containsExactly(
                seoul("2026-12-14T21:00:00"), seoul("2026-12-15T21:00:00"), seoul("2026-12-16T21:00:00"));
    }

    @Test
    @DisplayName("정거장은 항상 오름차순이다(역순·중복 없음)")
    void 오름차순이고_중복이_없다() {
        Instant from = seoul("2026-12-14T10:00:00");

        List<Instant> stops = DemoStops.between(from, from.plusSeconds(7 * 86400L), BATCH, SEOUL);

        assertThat(stops).hasSize(7).doesNotHaveDuplicates().isSorted();
    }

    @Test
    @DisplayName("현재 시각이 배치 시각 정각이면 그 정거장은 제외한다(시작은 포함하지 않는다)")
    void 시작_정각은_제외() {
        Instant from = seoul("2026-12-14T21:00:00");

        List<Instant> stops = DemoStops.between(from, from.plusSeconds(86400L), BATCH, SEOUL);

        // 12-14 21:00은 이미 지난 시각이라 빠지고, 목표(12-15 21:00 정각)는 포함된다
        assertThat(stops).containsExactly(seoul("2026-12-15T21:00:00"));
    }

    @Test
    @DisplayName("목표 시각이 배치 시각 정각이면 그 정거장을 포함하고, 1초 모자라면 제외한다(끝은 포함한다)")
    void 끝_정각은_포함_1초_전은_제외() {
        Instant from = seoul("2026-12-14T20:00:00");
        Instant target = seoul("2026-12-15T21:00:00");

        assertThat(DemoStops.between(from, target, BATCH, SEOUL))
                .containsExactly(seoul("2026-12-14T21:00:00"), seoul("2026-12-15T21:00:00"));
        assertThat(DemoStops.between(from, target.minusSeconds(1), BATCH, SEOUL))
                .containsExactly(seoul("2026-12-14T21:00:00"));
    }

    @Test
    @DisplayName("현재가 배치 시각 1초 전이면 그날 정거장을 포함한다")
    void 시작_1초_전은_포함() {
        Instant from = seoul("2026-12-14T20:59:59");

        List<Instant> stops = DemoStops.between(from, from.plusSeconds(86400L), BATCH, SEOUL);

        // 목표는 12-15 20:59:59라 12-15 21:00은 넘어서 제외, 12-14 21:00만 남는다
        assertThat(stops).containsExactly(seoul("2026-12-14T21:00:00"));
    }

    @Test
    @DisplayName("방 시간대 기준 현지 21:00이다(UTC 12:00이 아니다). 다른 시간대의 방은 그 시간대의 21:00이다")
    void 방_시간대_기준() {
        ZoneId newYork = ZoneId.of("America/New_York");
        // 뉴욕 2026-12-14 10:00(겨울, UTC-5) = 15:00Z
        Instant from = java.time.LocalDateTime.parse("2026-12-14T10:00:00").atZone(newYork).toInstant();

        List<Instant> stops = DemoStops.between(from, from.plusSeconds(86400L), BATCH, newYork);

        // 목표는 뉴욕 12-15 10:00이라 12-14 21:00(뉴욕)만 들어온다. 서울 21:00이나 UTC 21:00이면 이 값과 다르다
        assertThat(stops).containsExactly(ZonedDateTime.of(2026, 12, 14, 21, 0, 0, 0, newYork).toInstant());
    }

    @Test
    @DisplayName("방의 고충 처리 시각 설정(18:30)을 따른다")
    void 방_설정_시각을_따른다() {
        Instant from = seoul("2026-12-14T10:00:00");

        List<Instant> stops = DemoStops.between(from, from.plusSeconds(2 * 86400L), LocalTime.of(18, 30), SEOUL);

        assertThat(stops).containsExactly(seoul("2026-12-14T18:30:00"), seoul("2026-12-15T18:30:00"));
    }

    @Test
    @DisplayName("구간이 비어 있으면(목표가 시작과 같거나 앞) 정거장이 없다")
    void 구간이_비면_없다() {
        Instant from = seoul("2026-12-14T10:00:00");

        assertThat(DemoStops.between(from, from, BATCH, SEOUL)).isEmpty();
        assertThat(DemoStops.between(from, from.minusSeconds(1), BATCH, SEOUL)).isEmpty();
    }

    @Test
    @DisplayName("배치 시각이 지나 있고 목표가 같은 날 안이면 정거장이 없다")
    void 배치_사이에_걸리지_않으면_없다() {
        Instant from = seoul("2026-12-14T21:30:00");

        assertThat(DemoStops.between(from, seoul("2026-12-15T10:00:00"), BATCH, SEOUL)).isEmpty();
    }
}
