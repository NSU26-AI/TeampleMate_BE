/*
 * 실행 서버에 등록되는 B 포트 빈의 연결 상태를 고정하는 통합 테스트.
 * 담당 후보 포트는 실제 어댑터(RoomAssigneeCandidateAdapter)가 연결돼 있고(상세 동작은 RoomAssigneeCandidateAdapterTest),
 * 여기서는 없는 방을 빈 목록으로 조용히 답하지 않는지만 본다. 마일스톤 포트는 아직 임시 어댑터(항상 비어 있음)다.
 * 기준: 설계 2026-12-14-task-assignment-design.md 6절의 표. Fake(BFakePortConfig)는 일부러 가져오지 않는다.
 * A 구현이 연결되면 마일스톤 임시 어댑터 테스트는 어댑터와 함께 지운다.
 */
package com.teamplemate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teamplemate.conversation.port.MilestonePort;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.BApiExceptionHandler;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.task.port.AssigneeCandidatePort;
import java.time.Instant;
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
    @DisplayName("존재하지 않는 방의 후보 조회는 빈 목록이 아니라 RESOURCE_NOT_FOUND")
    void assigneeCandidatesOfMissingRoomNotFound() {
        AssigneeCandidatePort port = context.getBean(AssigneeCandidatePort.class);

        assertThatThrownBy(() -> port.findActiveProfiles(Long.MAX_VALUE, Instant.parse("2026-12-20T00:00:00Z")))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));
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
