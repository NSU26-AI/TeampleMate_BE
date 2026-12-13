/*
 * A 도메인과 연동하기 전, 실행 서버에 등록되는 임시 어댑터의 동작을 고정하는 통합 테스트.
 * 기준: 설계 2026-12-14-task-assignment-design.md 6절의 표. Fake(BFakePortConfig)는 일부러 가져오지 않는다.
 * A 구현이 연결되면 해당 테스트는 임시 어댑터와 함께 지운다.
 */
package com.teamplemate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teamplemate.conversation.port.MilestonePort;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.BApiExceptionHandler;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.CurrentMemberPort;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.task.port.AssigneeCandidatePort;
import java.time.Instant;
import java.time.ZoneId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

@SpringBootTest
@Import(PostgresTestConfig.class)
class BPortWiringTest {

    private final ApplicationContext context;

    @Autowired
    BPortWiringTest(ApplicationContext context) {
        this.context = context;
    }

    @Test
    @DisplayName("A 연동 전 현재 사용자 확인은 거절")
    void currentMemberRejected() {
        CurrentMemberPort port = context.getBean(CurrentMemberPort.class);

        assertThatThrownBy(() -> port.require(1L))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.UNAUTHENTICATED));
    }

    @Test
    @DisplayName("A 연동 전 후보 조회는 503")
    void assigneeCandidatesUnavailable() {
        AssigneeCandidatePort port = context.getBean(AssigneeCandidatePort.class);

        assertThatThrownBy(() -> port.findActiveProfiles(1L, Instant.parse("2026-12-20T00:00:00Z")))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
    }

    @Test
    @DisplayName("A 연동 전 방 시각은 서버 시각과 Asia/Seoul")
    void roomClockFollowsServer() {
        RoomClockPort port = context.getBean(RoomClockPort.class);

        // 서버 시각 자체가 기준이라 고정할 수 없으므로, 호출 앞뒤 시각 사이인지 확인한다
        Instant before = Instant.now();
        Instant now = port.roomNow(1L);
        Instant after = Instant.now();

        assertThat(now).isBetween(before, after);
        assertThat(port.roomZone(1L)).isEqualTo(ZoneId.of("Asia/Seoul"));
    }

    @Test
    @DisplayName("A 연동 전 마일스톤은 없음")
    void noMilestone() {
        MilestonePort port = context.getBean(MilestonePort.class);

        assertThat(port.dueOn(1L, 1L)).isEmpty();
    }

    @Test
    @DisplayName("B 오류 처리기가 컨텍스트에 등록된다")
    void exceptionHandlerRegistered() {
        assertThat(context.getBean(BApiExceptionHandler.class)).isNotNull();
    }
}
