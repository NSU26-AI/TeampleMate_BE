/*
 * FollowupLimitPolicy(팔로업 하루 1회 정책, F-11)의 단위 테스트.
 *
 * 무엇을 검증하나: 같은 방에서 같은 사람에게는 하루 1회까지만 묻는다(PRD F-11, CLAUDE.md 7절).
 * "하루"는 UTC 날짜나 직전 24시간이 아니라 방 timezone의 현지 날짜다
 * (ERD의 followups 방+팀원+현지 날짜 UNIQUE와 같은 기준).
 *
 * 범위: 넘겨받는 기록은 호출자가 같은 방·같은 사람으로 거른 것이라고 본다.
 * false일 때 429 FOLLOWUP_LIMIT을 내는 것은 호출자의 몫이라 여기서 검증하지 않는다.
 * 시각은 모두 고정값을 넘긴다.
 */
package com.teamplemate.conversation.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class FollowupLimitPolicyTest {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    private final FollowupLimitPolicy policy = new FollowupLimitPolicy();

    // offset이 붙은 ISO 8601 문자열("...+09:00", "...Z")을 Instant로 바꾼다.
    private static Instant at(String isoDateTime) {
        return OffsetDateTime.parse(isoDateTime).toInstant();
    }

    @Test
    @DisplayName("팔로업 기록이 없으면 물을 수 있다")
    void 기록이_없으면_허용() {
        // 빈 기록을 "이미 물음"으로 처리해 첫 질문까지 거절하는 구현을 막는다.
        boolean result = policy.canAsk(List.of(), at("2026-12-14T23:50:00+09:00"), SEOUL);

        assertThat(result).isTrue();
    }

    @Test
    @DisplayName("같은 현지 날짜에 이미 물었으면 시간이 많이 지났어도 거절한다")
    void 같은_날_두번째는_거절() {
        // 시간 간격이 벌어지면 같은 날에도 다시 허용하는 구현(예: N시간 쿨다운)을 막는다.
        List<Instant> asked = List.of(at("2026-12-14T00:10:00+09:00"));

        boolean result = policy.canAsk(asked, at("2026-12-14T23:50:00+09:00"), SEOUL);

        assertThat(result).isFalse();
    }

    @Test
    @DisplayName("현지 날짜가 바뀌면 20분 뒤라도 다시 물을 수 있다")
    void 자정을_넘기면_허용() {
        // "직전 24시간 안에 1회"로 잘못 구현하는 것을 막는다.
        List<Instant> asked = List.of(at("2026-12-13T23:50:00+09:00"));

        boolean result = policy.canAsk(asked, at("2026-12-14T00:10:00+09:00"), SEOUL);

        assertThat(result).isTrue();
    }

    @Test
    @DisplayName("UTC로는 같은 날이어도 방 timezone 날짜가 다르면 물을 수 있다")
    void UTC_같은날_서울_다른날은_허용() {
        // 서울 12-13 23:59와 12-14 00:01. UTC 날짜로 끊으면 둘 다 12-13이라 거절해 버린다.
        List<Instant> asked = List.of(at("2026-12-13T14:59:00Z"));

        boolean result = policy.canAsk(asked, at("2026-12-13T15:01:00Z"), SEOUL);

        assertThat(result).isTrue();
    }

    @Test
    @DisplayName("하루의 기준은 넘겨받은 방 timezone이다")
    void 방_timezone이_UTC면_거절() {
        // 바로 위와 같은 두 시각이라도 방이 UTC면 같은 날이다. 서울을 코드에 박아 넣는 것을 막는다.
        List<Instant> asked = List.of(at("2026-12-13T14:59:00Z"));

        boolean result = policy.canAsk(asked, at("2026-12-13T15:01:00Z"), ZoneOffset.UTC);

        assertThat(result).isFalse();
    }

    @Test
    @DisplayName("지난 날짜 기록이 섞여 있어도 오늘 기록이 하나라도 있으면 거절한다")
    void 여러_기록중_오늘_기록이_있으면_거절() {
        // 목록의 첫 번째(또는 마지막) 기록만 보는 구현을 막기 위해 오늘 기록을 가운데에 둔다.
        List<Instant> asked = List.of(
                at("2026-12-12T10:00:00+09:00"),
                at("2026-12-14T09:00:00+09:00"),
                at("2026-12-13T10:00:00+09:00"));

        boolean result = policy.canAsk(asked, at("2026-12-14T18:00:00+09:00"), SEOUL);

        assertThat(result).isFalse();
    }
}
