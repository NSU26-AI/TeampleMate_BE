/*
 * 마감, 결과 적용(1회·재시도·취소), 방장 결정(A069)을 확인한다.
 * 실제 처리기가 없는 MEETING_TIME 종류를 써서, 테스트용 처리기로 결과 적용만 따로 본다.
 */
package com.teamplemate.vote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.shared.port.OpenedVote;
import com.teamplemate.vote.entity.VoteKind;
import com.teamplemate.vote.service.BallotService;
import com.teamplemate.vote.service.NewVote;
import com.teamplemate.vote.service.VoteCloser;
import com.teamplemate.vote.service.VoteOutcome;
import com.teamplemate.vote.service.VoteResultHandler;
import com.teamplemate.vote.service.VoteService;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest(properties = "teamplemate.vote.close-cron=-")
@Import({PostgresTestConfig.class, BFakePortConfig.class, VoteCloseTest.Recording.class})
class VoteCloseTest {

    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");
    private static final Instant CLOSES = Instant.parse("2026-12-16T00:00:00Z");

    /** 불린 결과를 모으고, 정해 둔 예외를 한 번씩 던진다. 던지기 전에 DB에도 써서 롤백을 확인한다. */
    static class RecordingHandler implements VoteResultHandler {

        final List<VoteOutcome> applied = new ArrayList<>();
        final Deque<RuntimeException> failures = new ArrayDeque<>();
        private final JdbcTemplate jdbc;

        RecordingHandler(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        public VoteKind kind() {
            return VoteKind.MEETING_TIME;
        }

        @Override
        public void apply(VoteOutcome outcome) {
            jdbc.update("update rooms set name = '적용됨' where id = ?", outcome.roomId());
            RuntimeException failure = failures.poll();
            if (failure != null) {
                throw failure;
            }
            applied.add(outcome);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Recording {
        // 이 테스트는 MEETING_TIME 처리기를 기록용으로 바꿔 끼워 결과 적용만 따로 본다. 실제 처리기(회의 도메인)가 함께 있으면
        // 종류가 겹쳐 적용이 실패하므로 빈 정의를 뺀다
        @Bean
        static BeanDefinitionRegistryPostProcessor withoutMeetingTimeHandler() {
            return registry -> registry.removeBeanDefinition("meetingTimeResultHandler");
        }

        @Bean
        RecordingHandler recordingHandler(JdbcTemplate jdbc) {
            return new RecordingHandler(jdbc);
        }
    }

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private VoteService votes;
    @Autowired
    private BallotService ballots;
    @Autowired
    private VoteCloser closer;
    @Autowired
    private RecordingHandler handler;
    @Autowired
    private FakeCurrentMemberPort currentMember;
    @Autowired
    private FakeRoomClockPort clock;

    private MockMvc mvc;
    private long roomId;
    private long meetingId;
    private long owner;
    private long mate;

    @BeforeEach
    void seed() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        VoteRows.clear(jdbc);
        currentMember.clear();
        clock.clear();
        handler.applied.clear();
        handler.failures.clear();
        roomId = VoteRows.room(jdbc);
        owner = VoteRows.owner(jdbc, roomId);
        mate = VoteRows.member(jdbc, roomId, "나영", "ACTIVE");
        // 회의 시간 투표는 회의가 있어야 한다(DB CHECK)
        meetingId = jdbc.queryForObject("insert into meetings (room_id, status, version, created_at, updated_at) "
                + "values (?, 'VOTING', 0, now(), now()) returning id", Long.class, roomId);
        clock.setRoomNow(roomId, NOW);
        currentMember.signIn(roomId, owner, true);
    }

    @Test
    @DisplayName("단독 최다는 MAJORITY로 확정되고 여러 번 처리해도 한 번만 적용된다")
    void singleWinnerIsAppliedOnce() {
        OpenedVote vote = open();
        vote(vote, mate, 1);
        passDeadline();

        closer.process(roomId);
        closer.process(roomId);

        assertThat(handler.applied).extracting(VoteOutcome::label).containsExactly("B");
        assertThat(row(vote)).containsEntry("status", "APPLIED").containsEntry("resolution", "MAJORITY");
    }

    @Test
    @DisplayName("회의 시간 투표는 결과를 적용해도 팀 대화에 결과 메시지를 남기지 않는다(재배분 투표만 알린다, 이슈 #149)")
    void meetingVoteIsNotAnnounced() {
        OpenedVote vote = open();
        vote(vote, mate, 1);
        passDeadline();

        closer.process(roomId);

        assertThat(row(vote)).containsEntry("status", "APPLIED");
        assertThat(jdbc.queryForObject("select count(*) from messages where room_id = ? and kind = 'SUMMARY'",
                Integer.class, roomId)).isZero();
    }

    @Test
    @DisplayName("마감 전에는 아무것도 닫지 않는다")
    void openVoteIsLeftAlone() {
        OpenedVote vote = open();

        closer.process(roomId);

        assertThat(row(vote)).containsEntry("status", "OPEN");
    }

    @Test
    @DisplayName("동률은 방장만, 공동 1위 안에서만 결정한다")
    void tieWaitsForOwnerAndAllowsOnlyTiedOptions() throws Exception {
        OpenedVote vote = open();
        vote(vote, owner, 0);
        vote(vote, mate, 1);
        passDeadline();
        closer.process(roomId);
        assertThat(row(vote)).containsEntry("status", "CLOSED").containsEntry("winning_option_id", null);

        assertThat(resolve(vote, 2, "k-untied").getStatus()).isEqualTo(400);
        currentMember.signIn(roomId, mate, false);
        assertThat(resolve(vote, 0, "k-member").getStatus()).isEqualTo(403);
        currentMember.signIn(roomId, owner, true);
        MockHttpServletResponse response = resolve(vote, 0, "k-owner");

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString()).contains("\"status\":\"APPLIED\"");
        assertThat(row(vote)).containsEntry("resolution", "TIE_OWNER");
        assertThat(handler.applied).extracting(VoteOutcome::label).containsExactly("A");
    }

    @Test
    @DisplayName("무투표는 방장이 아무 선택지나 고른다. 같은 키는 다시 적용하지 않고, 다른 키는 409다")
    void noVotesOwnerPicksAnyOption() throws Exception {
        OpenedVote vote = open();
        passDeadline();

        assertThat(resolve(vote, 2, "k-1").getStatus()).isEqualTo(200);
        assertThat(resolve(vote, 2, "k-1").getStatus()).isEqualTo(200);
        assertThat(resolve(vote, 0, "k-2").getStatus()).isEqualTo(409);

        assertThat(row(vote)).containsEntry("resolution", "NO_VOTES_OWNER").containsEntry("status", "APPLIED");
        assertThat(handler.applied).hasSize(1);
    }

    @Test
    @DisplayName("일시 오류면 CLOSED로 남고 다음 처리에서 한 번 적용한다")
    void transientFailureKeepsClosedAndRetries() {
        OpenedVote vote = open();
        vote(vote, mate, 0);
        passDeadline();
        handler.failures.add(new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE));

        closer.process(roomId);
        assertThat(row(vote)).containsEntry("status", "CLOSED");
        closer.process(roomId);

        assertThat(row(vote)).containsEntry("status", "APPLIED");
        assertThat(handler.applied).hasSize(1);
    }

    @Test
    @DisplayName("적용할 수 없는 결과는 CANCELLED이고 처리기가 쓴 것도 롤백된다")
    void impossibleResultCancels() {
        OpenedVote vote = open();
        vote(vote, mate, 0);
        passDeadline();
        handler.failures.add(new ApiException(ErrorCode.INVALID_STATE));

        closer.process(roomId);

        assertThat(row(vote)).containsEntry("status", "CANCELLED");
        assertThat(jdbc.queryForObject("select name from rooms where id = ?", String.class, roomId)).isEqualTo("팀플");
    }

    private OpenedVote open() {
        return votes.open(new NewVote(roomId, VoteKind.MEETING_TIME, meetingId, null, null, "언제 만날까", CLOSES,
                List.of(option("A"), option("B"), option("C"))));
    }

    private static NewVote.NewOption option(String label) {
        return new NewVote.NewOption(label, "SELECT_SLOT", Map.of());
    }

    private void vote(OpenedVote vote, long memberId, int index) {
        ballots.cast(roomId, vote.voteId(), memberId, vote.options().get(index).optionId());
    }

    private void passDeadline() {
        clock.setRoomNow(roomId, CLOSES);
    }

    private MockHttpServletResponse resolve(OpenedVote vote, int index, String key) throws Exception {
        return mvc.perform(post("/api/v1/rooms/" + roomId + "/votes/" + vote.voteId() + "/resolution")
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"optionId\":\"" + vote.options().get(index).optionId() + "\"}"))
                .andReturn().getResponse();
    }

    private Map<String, Object> row(OpenedVote vote) {
        return jdbc.queryForMap("select status, resolution, winning_option_id from votes where id = ?", vote.voteId());
    }
}
