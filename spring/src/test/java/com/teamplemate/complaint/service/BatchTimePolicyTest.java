/*
 * 고충 배치 시각 계산(이슈 #30 작업 5, #51 작업 2)의 경계를 고정하는 단위 테스트. 시각은 방 timezone으로 계산한다.
 */
package com.teamplemate.complaint.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BatchTimePolicyTest {

    private final BatchTimePolicy policy = new BatchTimePolicy();

    @ParameterizedTest(name = "{0} 다음 배치는 {1}")
    @CsvSource({
            "2026-12-14T20:59:00+09:00, 2026-12-14T21:00:00+09:00",
            "2026-12-14T21:00:00+09:00, 2026-12-14T21:00:00+09:00",
            "2026-12-14T21:01:00+09:00, 2026-12-15T21:00:00+09:00",
            // UTC 날짜는 14일이지만 서울은 15일 00:30이다
            "2026-12-14T15:30:00Z,      2026-12-15T21:00:00+09:00"
    })
    @DisplayName("기준 시각 이후(같은 시각 포함) 첫 배치 시각을 방 timezone으로 구한다")
    void firstBatchAtOrAfter(String base, String expected) {
        Instant result = policy.firstBatchAtOrAfter(instant(base), LocalTime.of(21, 0), ZoneId.of("Asia/Seoul"));

        assertThat(result).isEqualTo(instant(expected));
    }

    @ParameterizedTest(name = "{0} 직전 배치는 {1}")
    @CsvSource({
            "2026-12-14T20:59:00+09:00, 2026-12-13T21:00:00+09:00",
            "2026-12-14T21:00:00+09:00, 2026-12-14T21:00:00+09:00",
            "2026-12-14T21:01:00+09:00, 2026-12-14T21:00:00+09:00",
            // UTC 날짜는 14일이지만 서울은 15일 00:30이다
            "2026-12-14T15:30:00Z,      2026-12-14T21:00:00+09:00"
    })
    @DisplayName("기준 시각 이전(같은 시각 포함) 마지막 배치 시각을 방 timezone으로 구한다")
    void lastBatchAtOrBefore(String now, String expected) {
        Instant result = policy.lastBatchAtOrBefore(instant(now), LocalTime.of(21, 0), ZoneId.of("Asia/Seoul"));

        assertThat(result).isEqualTo(instant(expected));
    }

    private static Instant instant(String value) {
        return OffsetDateTime.parse(value).toInstant();
    }
}
