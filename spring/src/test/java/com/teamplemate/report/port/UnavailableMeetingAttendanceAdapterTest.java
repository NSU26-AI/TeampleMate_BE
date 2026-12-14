/*
 * 임시 어댑터의 동작을 고정하는 단위 테스트. A 구현이 연결되면 어댑터와 함께 지운다.
 * 기준: complaint의 UnavailableAttendanceAdapter와 같은 정책. 빈 목록을 돌려주면 "참석 기록 없음"으로 읽혀
 * 기여 집계가 조용히 틀리므로 503(DEPENDENCY_UNAVAILABLE)으로 알려야 한다.
 */
package com.teamplemate.report.port;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class UnavailableMeetingAttendanceAdapterTest {

    @Test
    @DisplayName("A 연동 전 회의 참석 조회는 빈 목록이 아니라 503")
    void attendanceIsUnavailable() {
        var adapter = new UnavailableMeetingAttendanceAdapter();

        assertThatThrownBy(() -> adapter.attendance(1L, Instant.parse("2026-12-01T00:00:00Z"),
                Instant.parse("2026-12-15T00:00:00Z")))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
    }
}
