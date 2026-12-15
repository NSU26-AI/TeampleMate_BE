/*
 * 가용 시간 계산 규칙(AvailabilityPolicy)을 DB 없이 고정한다(이슈 #109, 사용자 결정 A: 매일 09:00~22:00).
 *
 * 막으려는 잘못: 바쁜 구간이 겹쳐 있을 때 두 번 빼는 것, 가용 창 밖의 수업을 빼서 가용 시간이 줄어드는 것,
 * "지금" 이전 시간까지 세는 것, 방 시간대 대신 UTC로 하루를 자르는 것(CLAUDE.md 6절: 방 timezone으로 계산).
 * 모든 시각은 Asia/Seoul(+09:00)로 쓴다. 가용 창은 09:00~22:00이라 하루 최대 780분이다.
 */
package com.teamplemate.task.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.task.service.AvailabilityPolicy.Busy;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AvailabilityPolicyTest {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    private static Instant at(String local) {
        // "2026-12-16T10:00" 같은 현지 시각을 Seoul 기준 Instant로 바꾼다
        return java.time.LocalDateTime.parse(local).atZone(SEOUL).toInstant();
    }

    private static Busy busy(String from, String to) {
        return new Busy(at(from), at(to));
    }

    @Test
    @DisplayName("바쁜 곳이 없는 하루는 09:00~22:00, 780분이다")
    void emptyDay() {
        int minutes = AvailabilityPolicy.availableMinutes(
                at("2026-12-16T00:00"), at("2026-12-17T00:00"), SEOUL, List.of());
        assertThat(minutes).isEqualTo(780);
    }

    @Test
    @DisplayName("수업 10:00~12:00이 있으면 120분을 뺀다")
    void oneClass() {
        int minutes = AvailabilityPolicy.availableMinutes(
                at("2026-12-16T00:00"), at("2026-12-17T00:00"), SEOUL,
                List.of(busy("2026-12-16T10:00", "2026-12-16T12:00")));
        assertThat(minutes).isEqualTo(660);
    }

    @Test
    @DisplayName("겹치는 수업 10~12시와 11~13시는 합쳐서 180분만 뺀다(두 번 빼지 않는다)")
    void overlappingBusyIsMerged() {
        int minutes = AvailabilityPolicy.availableMinutes(
                at("2026-12-16T00:00"), at("2026-12-17T00:00"), SEOUL,
                List.of(busy("2026-12-16T10:00", "2026-12-16T12:00"), busy("2026-12-16T11:00", "2026-12-16T13:00")));
        assertThat(minutes).isEqualTo(600);
    }

    @Test
    @DisplayName("가용 창 밖(07:00~08:00)의 일정은 가용 시간을 줄이지 않는다")
    void busyOutsideWindowIgnored() {
        int minutes = AvailabilityPolicy.availableMinutes(
                at("2026-12-16T00:00"), at("2026-12-17T00:00"), SEOUL,
                List.of(busy("2026-12-16T07:00", "2026-12-16T08:00")));
        assertThat(minutes).isEqualTo(780);
    }

    @Test
    @DisplayName("창에 걸친 일정(08:00~10:00)은 창 안의 60분만 뺀다")
    void busyPartiallyInsideWindow() {
        int minutes = AvailabilityPolicy.availableMinutes(
                at("2026-12-16T00:00"), at("2026-12-17T00:00"), SEOUL,
                List.of(busy("2026-12-16T08:00", "2026-12-16T10:00")));
        assertThat(minutes).isEqualTo(720);
    }

    @Test
    @DisplayName("지금이 15:00이면 그날은 15:00~22:00, 420분만 센다")
    void startsFromNow() {
        int minutes = AvailabilityPolicy.availableMinutes(
                at("2026-12-16T15:00"), at("2026-12-17T00:00"), SEOUL, List.of());
        assertThat(minutes).isEqualTo(420);
    }

    @Test
    @DisplayName("마감이 15:00이면 그날은 09:00~15:00, 360분까지만 센다")
    void endsAtUntil() {
        int minutes = AvailabilityPolicy.availableMinutes(
                at("2026-12-16T00:00"), at("2026-12-16T15:00"), SEOUL, List.of());
        assertThat(minutes).isEqualTo(360);
    }

    @Test
    @DisplayName("이틀이면 날마다 창을 따로 세어 더한다")
    void twoDays() {
        int minutes = AvailabilityPolicy.availableMinutes(
                at("2026-12-16T00:00"), at("2026-12-18T00:00"), SEOUL,
                List.of(busy("2026-12-17T09:00", "2026-12-17T10:00")));
        assertThat(minutes).isEqualTo(780 + 720);
    }

    @Test
    @DisplayName("자정을 넘기는 일정은 다음 날 창에서만 빠진다")
    void busyAcrossMidnight() {
        // 23:00~다음 날 10:00: 첫날 창(~22:00)에는 영향이 없고 다음 날 09:00~10:00 60분만 뺀다
        int minutes = AvailabilityPolicy.availableMinutes(
                at("2026-12-16T00:00"), at("2026-12-18T00:00"), SEOUL,
                List.of(busy("2026-12-16T23:00", "2026-12-17T10:00")));
        assertThat(minutes).isEqualTo(780 + 720);
    }

    @Test
    @DisplayName("마감이 지금 이전이거나 같으면 0분이다")
    void untilNotAfterNow() {
        assertThat(AvailabilityPolicy.availableMinutes(
                at("2026-12-16T10:00"), at("2026-12-16T10:00"), SEOUL, List.of())).isZero();
        assertThat(AvailabilityPolicy.availableMinutes(
                at("2026-12-16T10:00"), at("2026-12-15T10:00"), SEOUL, List.of())).isZero();
    }

    @Test
    @DisplayName("하루는 방 시간대(서울)로 자른다: UTC로 자르면 480분이 나오는 입력에서 240분이어야 한다")
    void usesRoomZoneNotUtc() {
        // 이 테스트가 막는 것: 정책이 방 시간대 대신 UTC로 하루와 09~22시 창을 계산하는 잘못.
        // 입력: from = 2026-12-14T14:00Z (서울 월요일 23:00), until = 2026-12-15T04:00Z (서울 화요일 13:00).
        // 서울 기준(옳은 값): 월요일 23:00은 창(09~22시) 밖이라 0분,
        //   화요일은 09:00~13:00 = 240분 -> 합계 240분.
        // UTC로 잘못 세면: 14일 14:00Z~22:00Z = 480분,
        //   15일은 창 시작 09:00Z가 until(04:00Z)보다 늦어 0분 -> 합계 480분.
        // 두 값이 달라서 UTC 오류가 생기면 이 단언이 실패한다.
        int minutes = AvailabilityPolicy.availableMinutes(
                Instant.parse("2026-12-14T14:00:00Z"), Instant.parse("2026-12-15T04:00:00Z"), SEOUL, List.of());
        assertThat(minutes).isEqualTo(240);
    }

    @Test
    @DisplayName("너무 먼 마감은 366일까지만 센다(바쁨 조회의 최대 구간과 같다)")
    void rangeIsCapped() {
        int minutes = AvailabilityPolicy.availableMinutes(
                at("2026-12-16T00:00"), at("2030-12-16T00:00"), SEOUL, List.of());
        assertThat(minutes).isEqualTo(366 * 780);
    }
}
