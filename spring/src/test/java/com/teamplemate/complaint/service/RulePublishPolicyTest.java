/*
 * RulePublishPolicy(규칙 제안의 게시 조건과 승인 만료 정책, F-20)의 단위 테스트.
 *
 * 무엇을 검증하나: 사람 확인 없이 고충이 팀에 올라가는 일을 막는 규칙이다
 * (PRD F-20, ERD "익명 고충", CLAUDE.md 7절).
 *  1. 게시에는 검토 통과 기록이 있어야 한다.
 *  2. 고충에서 나온 제안이면 제보자의 APPROVED까지 있어야 한다. 데이터 패턴 제안은 제보자 확인을 건너뛴다.
 *  3. 한 번 게시한 제안은 다시 게시하지 않는다.
 *  4. 승인 요청 후 24시간이 지나면 만료로 본다.
 *
 * 범위: 제안 버전·content_hash 일치 확인과 게시 시각(고충 배치 시각) 검사는 저장 데이터가 필요해
 * 여기서 다루지 않는다(서비스 단계에서 검증한다).
 * 시스템 시계를 쓰지 않고 고정한 시각을 넘긴다.
 */
package com.teamplemate.complaint.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;

class RulePublishPolicyTest {

    // 제보자에게 승인을 요청한 시각(고정값).
    private static final Instant REQUESTED_AT = Instant.parse("2026-12-13T12:00:00Z");

    private final RulePublishPolicy policy = new RulePublishPolicy();

    // --- 게시 조건 ---

    @Test
    @DisplayName("고충 제안은 검토를 통과하고 제보자가 승인했으면 게시할 수 있다")
    void 고충_제안_검토통과_승인() {
        assertThat(policy.canPublish(true, true, ApprovalStatus.APPROVED, false)).isTrue();
    }

    @ParameterizedTest(name = "승인 상태 {0}")
    @EnumSource(value = ApprovalStatus.class, mode = EnumSource.Mode.EXCLUDE, names = "APPROVED")
    @NullSource
    @DisplayName("고충 제안은 승인 대기·거절·만료이거나 승인 기록이 없으면 게시할 수 없다")
    void 고충_제안_승인_없으면_거절(ApprovalStatus approval) {
        assertThat(policy.canPublish(true, true, approval, false)).isFalse();
    }

    @Test
    @DisplayName("검토를 통과하지 못한 고충 제안은 제보자가 승인했어도 게시할 수 없다")
    void 고충_제안_검토_실패() {
        assertThat(policy.canPublish(false, true, ApprovalStatus.APPROVED, false)).isFalse();
    }

    @Test
    @DisplayName("데이터만 보고 만든 제안은 검토를 통과하면 확인 카드 없이 게시할 수 있다")
    void 데이터_제안_검토통과() {
        assertThat(policy.canPublish(true, false, null, false)).isTrue();
    }

    @Test
    @DisplayName("데이터만 보고 만든 제안도 검토를 통과하지 못하면 게시할 수 없다")
    void 데이터_제안_검토_실패() {
        // "고충이 아니면 무조건 게시"하는 구현을 막는다. 검토는 출처와 상관없이 필수다.
        assertThat(policy.canPublish(false, false, null, false)).isFalse();
    }

    @Test
    @DisplayName("데이터 패턴 제안인데 승인 기록이 붙어 있으면 게시할 수 없다")
    void 데이터_제안에_승인기록이_있으면_거절() {
        // 고충 제안의 출처가 데이터 패턴으로 잘못 매핑돼도, 제보자가 거절한 제안이 게시되지 않게 막는다.
        assertThat(policy.canPublish(true, false, ApprovalStatus.REJECTED, false)).isFalse();
    }

    @Test
    @DisplayName("이미 게시한 고충 제안은 조건이 모두 맞아도 다시 게시할 수 없다")
    void 고충_제안_중복_게시_거절() {
        assertThat(policy.canPublish(true, true, ApprovalStatus.APPROVED, true)).isFalse();
    }

    @Test
    @DisplayName("이미 게시한 데이터 패턴 제안은 다시 게시할 수 없다")
    void 데이터_제안_중복_게시_거절() {
        // 중복 게시 검사를 고충 제안 쪽에만 둔 구현을 막는다.
        assertThat(policy.canPublish(true, false, null, true)).isFalse();
    }

    @Test
    @DisplayName("승인 상태는 openapi Approval.status의 4종이다")
    void 승인_상태는_4종() {
        // 위의 거절 테스트는 "APPROVED를 뺀 전부"를 돌기 때문에, 상태가 빠지면 검사 대상이 조용히 줄어든다.
        assertThat(ApprovalStatus.values())
                .extracting(Enum::name)
                .containsExactlyInAnyOrder("PENDING", "APPROVED", "REJECTED", "EXPIRED");
    }

    // --- 승인 만료 ---

    @Test
    @DisplayName("승인을 요청한 직후에는 만료가 아니다")
    void 요청_직후() {
        assertThat(policy.isExpired(REQUESTED_AT, REQUESTED_AT)).isFalse();
    }

    @Test
    @DisplayName("승인 요청 후 24시간이 되기 1초 전까지는 만료가 아니다")
    void 만료_1초_전() {
        Instant now = REQUESTED_AT.plus(Duration.ofHours(24)).minusSeconds(1);

        assertThat(policy.isExpired(REQUESTED_AT, now)).isFalse();
    }

    @Test
    @DisplayName("승인 요청 후 정확히 24시간이 되면 만료다")
    void 정확히_24시간() {
        Instant now = REQUESTED_AT.plus(Duration.ofHours(24));

        assertThat(policy.isExpired(REQUESTED_AT, now)).isTrue();
    }

    @Test
    @DisplayName("24시간이 한참 지난 뒤에도 만료다")
    void 이틀_뒤() {
        // 정확히 24시간인 순간만 만료로 보는(같음 비교) 구현을 막는다. 서버가 꺼져 있다 켜질 수 있다.
        Instant now = REQUESTED_AT.plus(Duration.ofDays(2));

        assertThat(policy.isExpired(REQUESTED_AT, now)).isTrue();
    }
}
