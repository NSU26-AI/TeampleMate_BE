/*
 * 통합 테스트가 다른 도메인 포트를 Fake로 바꿔 끼우는 설정.
 * @Import(BFakePortConfig.class) 로 가져다 쓰고, 값을 바꾸려면 Fake 타입으로 주입받아 메서드를 부른다.
 * 컨텍스트는 테스트 사이에 재사용되므로 각 테스트가 필요한 값을 @BeforeEach 에서 다시 넣는다.
 */
package com.teamplemate;

import com.teamplemate.agentrun.port.FakeAgentRunnerPort;
import com.teamplemate.complaint.port.FakeAttendancePort;
import com.teamplemate.complaint.port.FakeComplaintClassifierPort;
import com.teamplemate.complaint.port.FakeMemberNamePort;
import com.teamplemate.complaint.port.FakeReviewGatewayPort;
import com.teamplemate.complaint.port.FakeRoomSettingsPort;
import com.teamplemate.conversation.port.FakeMemberDisplayNamePort;
import com.teamplemate.conversation.port.FakeMilestonePort;
import com.teamplemate.conversation.port.FakePushPort;
import com.teamplemate.meeting.port.FakeAiMeetingClient;
import com.teamplemate.meeting.port.FakeBlockedTaskPort;
import com.teamplemate.meeting.port.FakeEmbeddingClient;
import com.teamplemate.meeting.port.FakeMeetingCandidatePort;
import com.teamplemate.meeting.port.FakeMeetingJobPort;
import com.teamplemate.report.port.FakeMeetingAttendancePort;
import com.teamplemate.shared.port.FakeActiveRoomPort;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeReportRoomPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.task.port.FakeAssigneeCandidatePort;
import com.teamplemate.task.port.FakeReassignVotePort;
import com.teamplemate.task.port.FakeStepSuggestionPort;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

// @Primary: 실행 서버용 어댑터 빈도 함께 등록되므로, 주입할 때 Fake가 선택되게 한다
@TestConfiguration(proxyBeanMethods = false)
public class BFakePortConfig {

    @Bean
    @Primary
    FakeCurrentMemberPort fakeCurrentMemberPort() {
        return new FakeCurrentMemberPort();
    }

    @Bean
    @Primary
    FakeAssigneeCandidatePort fakeAssigneeCandidatePort() {
        return new FakeAssigneeCandidatePort();
    }

    @Bean
    @Primary
    FakeRoomClockPort fakeRoomClockPort() {
        return new FakeRoomClockPort();
    }

    @Bean
    @Primary
    FakeMilestonePort fakeMilestonePort() {
        return new FakeMilestonePort();
    }

    @Bean
    @Primary
    FakePushPort fakePushPort() {
        return new FakePushPort();
    }

    @Bean
    @Primary
    FakeMemberDisplayNamePort fakeMemberDisplayNamePort() {
        return new FakeMemberDisplayNamePort();
    }

    @Bean
    @Primary
    FakeReassignVotePort fakeReassignVotePort() {
        return new FakeReassignVotePort();
    }

    @Bean
    @Primary
    FakeMemberNamePort fakeMemberNamePort() {
        return new FakeMemberNamePort();
    }

    @Bean
    @Primary
    FakeAttendancePort fakeAttendancePort() {
        return new FakeAttendancePort();
    }

    @Bean
    @Primary
    FakeRoomSettingsPort fakeRoomSettingsPort() {
        return new FakeRoomSettingsPort();
    }

    // AI 서버를 부르지 않는다. 실제 HTTP 어댑터는 테스트가 구체 클래스로 꺼내 따로 확인한다
    @Bean
    @Primary
    FakeComplaintClassifierPort fakeComplaintClassifierPort() {
        return new FakeComplaintClassifierPort();
    }

    // AI 서버를 부르지 않는다. 실제 HTTP 어댑터는 ProposalReviewApiTest가 구체 클래스로 꺼내 따로 확인한다
    @Bean
    @Primary
    FakeReviewGatewayPort fakeReviewGatewayPort() {
        return new FakeReviewGatewayPort();
    }

    // AI 서버를 부르지 않는다. 실제 HTTP 어댑터는 HttpAgentRunnerAdapterTest가 따로 확인한다
    @Bean
    @Primary
    FakeAgentRunnerPort fakeAgentRunnerPort() {
        return new FakeAgentRunnerPort();
    }

    // 활성 방 목록(A 소유 포트). 실제 어댑터는 rooms를 읽으므로, 정기 점검 테스트는 Fake로 대상 방을 정한다
    @Bean
    @Primary
    FakeActiveRoomPort fakeActiveRoomPort() {
        return new FakeActiveRoomPort();
    }

    // 방·팀원 조회(A 소유 포트). 실제 어댑터는 rooms, room_members를 읽으므로 리포트 서비스 테스트는 Fake로 값을 정한다
    @Bean
    @Primary
    FakeReportRoomPort fakeReportRoomPort() {
        return new FakeReportRoomPort();
    }

    // 회의 참석(A 소유 포트). 실제 임시 어댑터는 503이므로 리포트 서비스 테스트는 Fake로 참석 사실을 정한다
    @Bean
    @Primary
    FakeMeetingAttendancePort fakeMeetingAttendancePort() {
        return new FakeMeetingAttendancePort();
    }

    // AI 서버를 부르지 않는다. 실제 HTTP 어댑터는 HttpStepSuggestionAdapterTest가 따로 확인한다
    @Bean
    @Primary
    FakeStepSuggestionPort fakeStepSuggestionPort() {
        return new FakeStepSuggestionPort();
    }

    // jobs 테이블(팀원 PR #78)이 main에 없어 운영 빈은 503 임시 어댑터다. 회의 정리 테스트는 메모리 Fake로 작업을 기록한다
    @Bean
    @Primary
    FakeMeetingJobPort fakeMeetingJobPort() {
        return new FakeMeetingJobPort();
    }

    // AI 서버를 부르지 않는다. 실제 HTTP 클라이언트는 HttpAiMeetingClientTest가 따로 확인한다
    @Bean
    @Primary
    FakeAiMeetingClient fakeAiMeetingClient() {
        return new FakeAiMeetingClient();
    }

    // 임베딩 서버(AI 서버 /internal/v1/embeddings)를 부르지 않는다. 실제 HTTP 클라이언트는 HttpEmbeddingClientTest가 확인한다
    @Bean
    @Primary
    FakeEmbeddingClient fakeEmbeddingClient() {
        return new FakeEmbeddingClient();
    }

    // 후보 저장(A040, 소현 #116)이 main에 없어 운영 빈은 503 임시 어댑터다. 시간 투표 테스트는 Fake로 후보를 넣는다
    @Bean
    @Primary
    FakeMeetingCandidatePort fakeMeetingCandidatePort() {
        return new FakeMeetingCandidatePort();
    }

    // 막힌 업무 조회(#114)가 붙기 전 운영 빈은 빈 목록 임시 어댑터다. 확정 테스트는 Fake로 제목을 넣는다
    @Bean
    @Primary
    FakeBlockedTaskPort fakeBlockedTaskPort() {
        return new FakeBlockedTaskPort();
    }
}
