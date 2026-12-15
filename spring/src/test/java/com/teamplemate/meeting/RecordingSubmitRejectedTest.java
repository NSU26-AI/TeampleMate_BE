/*
 * 비동기 실행기가 가득 차 파이프라인 제출이 거절되는 경로 검증(I-1). 막으려는 잘못:
 *  - 202를 이미 준 뒤 제출이 거절됐는데 작업이 QUEUED로 방치되는 것
 *  - 회의가 PROCESSING에 갇혀 다시 정리도 수동 입력도 못 하는 것
 * 포화는 실행기 빈을 가짜로 바꿔 TaskRejectedException을 던지게 흉내 낸다(파이프라인과 abort는 진짜가 돈다).
 * 빈 교체 때문에 컨텍스트가 달라지므로 다른 테스트와 분리된 클래스로 둔다.
 */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.file.TestObjectStorage;
import com.teamplemate.meeting.port.FakeMeetingJobPort;
import com.teamplemate.meeting.service.MeetingCreationService;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.vote.VoteRows;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class, TestObjectStorage.Config.class})
class RecordingSubmitRejectedTest {

    private static final Instant STARTS = Instant.parse("2026-12-16T01:00:00Z");
    private static final Instant ENDS = Instant.parse("2026-12-16T02:00:00Z");

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private MeetingCreationService creation;
    @Autowired
    private FakeCurrentMemberPort currentMember;
    @Autowired
    private FakeRoomClockPort clock;
    @Autowired
    private FakeMeetingJobPort jobs;
    // 파이프라인의 @Async 실행기를 가짜로 바꿔 모든 제출이 거절되게 한다(대기열 포화와 같은 결과)
    @MockitoBean(name = "meetingProcessExecutor")
    private ThreadPoolTaskExecutor executor;

    @AfterEach
    void clearAuth() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("실행기가 가득 차 제출이 거절되면 작업은 FAILED(DEPENDENCY_UNAVAILABLE), 회의는 SCHEDULED로 돌아간다")
    void rejectedSubmissionClosesJobAndRevertsMeeting() throws Exception {
        VoteRows.clear(jdbc);
        currentMember.clear();
        clock.clear();
        jobs.clear();
        long roomId = VoteRows.room(jdbc);
        long owner = VoteRows.owner(jdbc, roomId);
        long meetingId = creation.createScheduled(roomId, STARTS, ENDS, List.of(owner));
        MeetingTestRows.consent(jdbc, meetingId, owner);
        long userId = MeetingTestRows.userIdOf(jdbc, owner);
        long fileId = MeetingTestRows.file(jdbc, userId, roomId, "RECORDING");
        clock.setRoomNow(roomId, ENDS.plusSeconds(60));
        currentMember.signIn(roomId, owner, true);
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").subject(String.valueOf(userId)).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        doThrow(new TaskRejectedException("포화")).when(executor).execute(any(Runnable.class));
        doThrow(new TaskRejectedException("포화")).when(executor).submit(any(java.util.concurrent.Callable.class));
        doThrow(new TaskRejectedException("포화")).when(executor).submit(any(Runnable.class));
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();

        MockHttpServletResponse response = mvc.perform(post("/api/v1/rooms/" + roomId + "/meetings/" + meetingId
                + "/recording-processes").header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content("{\"fileId\":\"" + fileId + "\"}"))
                .andReturn().getResponse();

        // 202는 이미 정해졌고, 실패는 작업 상태로 알린다
        assertThat(response.getStatus()).isEqualTo(202);
        assertThat(jobs.all()).hasSize(1);
        assertThat(jobs.all().getFirst().status).isEqualTo("FAILED");
        assertThat(jobs.all().getFirst().errorCode).isEqualTo("DEPENDENCY_UNAVAILABLE");
        assertThat(jdbc.queryForObject("select status from meetings where id = ?", String.class, meetingId))
                .isEqualTo("SCHEDULED");
    }
}
