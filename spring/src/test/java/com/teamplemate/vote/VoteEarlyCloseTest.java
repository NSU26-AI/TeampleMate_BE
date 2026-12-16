/*
 * 유권자 전원이 투표하면 마감 시각(closesAt) 전에 바로 닫고 결과를 적용하는 규칙(#147)을 확인한다.
 *
 * 근거: 사용자 확정 요구사항. 마감 시각 규칙과 스케줄러 마감은 그대로이고, 전원 투표는 "더 일찍 닫는 길"만 더한다.
 * 유권자는 투표를 열 때 고정된 vote_eligible_members 스냅샷이다(방 멤버가 나중에 늘어도 전원 판정은 스냅샷 기준).
 * VoteCloseTest와 같은 방식으로 MEETING_TIME 처리기를 기록용으로 바꿔 끼워 결과 적용만 따로 본다.
 */
package com.teamplemate.vote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.shared.dto.VoteResponse;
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
import com.teamplemate.vote.service.VoteService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest(properties = "teamplemate.vote.close-cron=-")
@Import({PostgresTestConfig.class, BFakePortConfig.class, VoteCloseTest.Recording.class})
class VoteEarlyCloseTest {

    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");
    // 마감 시각은 하루 뒤다. 이 테스트에서는 시계를 마감 이후로 옮기지 않는다(전원 투표만으로 닫혀야 하므로)
    private static final Instant CLOSES = Instant.parse("2026-12-16T00:00:00Z");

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
    private VoteCloseTest.RecordingHandler handler;
    @Autowired
    private FakeCurrentMemberPort currentMember;
    @Autowired
    private FakeRoomClockPort clock;

    private MockMvc mvc;
    private long roomId;
    private long meetingId;
    private long owner;
    private long mate;
    private long third;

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
        third = VoteRows.member(jdbc, roomId, "다온", "ACTIVE");
        meetingId = jdbc.queryForObject("insert into meetings (room_id, status, version, created_at, updated_at) "
                + "values (?, 'VOTING', 0, now(), now()) returning id", Long.class, roomId);
        clock.setRoomNow(roomId, NOW);
        currentMember.signIn(roomId, owner, true);
    }

    @Test
    @DisplayName("전원이 투표하면 마감 시각 전에 단독 최다가 MAJORITY로 확정·적용되고 다시 처리해도 한 번만 적용된다")
    void allVotedClosesEarlyAndAppliesOnce() {
        OpenedVote vote = open();
        vote(vote, owner, 0);
        vote(vote, mate, 1);
        // 아직 한 명이 안 냈으므로 열려 있다
        assertThat(row(vote)).containsEntry("status", "OPEN");
        vote(vote, third, 1);

        // 시계는 NOW 그대로(마감 전). cast가 돌아온 시점에 이미 적용이 끝나 있어야 한다
        assertThat(row(vote)).containsEntry("status", "APPLIED").containsEntry("resolution", "MAJORITY");
        assertThat(handler.applied).extracting(VoteOutcome::label).containsExactly("B");

        closer.process(roomId);
        closer.process(roomId);
        assertThat(handler.applied).hasSize(1);
    }

    @Test
    @DisplayName("일부만 투표하면 OPEN을 유지하고 표를 바꿀 수 있으며 아무것도 적용하지 않는다")
    void partialVotesKeepOpenAndAllowChange() {
        OpenedVote vote = open();
        vote(vote, owner, 0);
        vote(vote, mate, 1);
        vote(vote, mate, 2); // 표 변경(A068)

        assertThat(row(vote)).containsEntry("status", "OPEN");
        assertThat(handler.applied).isEmpty();
        assertThat(jdbc.queryForObject("select option_id from ballots where vote_id = ? and member_id = ?",
                Long.class, vote.voteId(), mate)).isEqualTo(vote.options().get(2).optionId());
    }

    @Test
    @DisplayName("전원 투표가 동률이면 CLOSED로 남고 winning_option_id가 비며 방장 결정(A069)으로 이어진다")
    void allVotedTieWaitsForOwner() throws Exception {
        OpenedVote vote = open();
        vote(vote, owner, 0);
        vote(vote, mate, 1);
        vote(vote, third, 2);

        assertThat(row(vote)).containsEntry("status", "CLOSED").containsEntry("winning_option_id", null);
        assertThat(handler.applied).isEmpty();

        MockHttpServletResponse response = resolve(vote, 1, "k-owner");
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(row(vote)).containsEntry("status", "APPLIED").containsEntry("resolution", "TIE_OWNER");
        assertThat(handler.applied).extracting(VoteOutcome::label).containsExactly("B");
    }

    @Test
    @DisplayName("전원 투표로 닫힌 뒤 같은 사람이 다시 투표하면 INVALID_STATE(마감한 투표입니다)")
    void castAfterEarlyCloseIsRejected() {
        OpenedVote vote = open();
        vote(vote, owner, 0);
        vote(vote, mate, 0);
        vote(vote, third, 0);

        assertThatThrownBy(() -> vote(vote, third, 1))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE);
                    assertThat(e.getMessage()).contains("마감한 투표입니다.");
                });
    }

    @Test
    @DisplayName("마지막 표를 낸 사람의 응답(VoteResponse)에 닫힘 이후 상태가 반영된다")
    void lastBallotResponseShowsClosedStatus() {
        OpenedVote vote = open();
        vote(vote, owner, 0);
        VoteResponse notLast = ballots.cast(roomId, vote.voteId(), mate, vote.options().get(0).optionId());
        assertThat(notLast.status()).isEqualTo("OPEN");

        VoteResponse last = ballots.cast(roomId, vote.voteId(), third, vote.options().get(0).optionId());

        // 단독 최다라 적용까지 끝난 뒤의 조회 결과여야 한다
        assertThat(last.status()).isEqualTo("APPLIED");
    }

    @Test
    @DisplayName("전원 투표 직후 처리기가 일시 오류를 내도 CLOSED로 남고 다음 처리에서 한 번 적용한다")
    void transientFailureAfterEarlyCloseRetries() {
        OpenedVote vote = open();
        vote(vote, owner, 0);
        vote(vote, mate, 0);
        handler.failures.add(new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE));

        // 적용 실패가 투표 요청을 실패시키면 안 된다(마감은 남아야 한다)
        VoteResponse last = ballots.cast(roomId, vote.voteId(), third, vote.options().get(0).optionId());

        assertThat(last.status()).isEqualTo("CLOSED");
        assertThat(row(vote)).containsEntry("status", "CLOSED");
        closer.process(roomId);
        assertThat(row(vote)).containsEntry("status", "APPLIED");
        assertThat(handler.applied).hasSize(1);
    }

    @Test
    @DisplayName("스냅샷 밖 인물은 투표할 수 없고 표 수에 세지 않으며, 전원 판정은 스냅샷 기준이다")
    void nonEligibleMemberIsIgnoredAndSnapshotDecidesAll() {
        OpenedVote vote = open();
        // 투표를 연 뒤에 들어온 방 멤버는 유권자 스냅샷에 없다
        long latecomer = VoteRows.member(jdbc, roomId, "늦참", "ACTIVE");

        assertThatThrownBy(() -> vote(vote, latecomer, 0))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.FORBIDDEN));
        assertThat(jdbc.queryForObject("select count(*) from ballots where vote_id = ?", Integer.class,
                vote.voteId())).isZero();

        vote(vote, owner, 0);
        vote(vote, mate, 0);
        assertThat(row(vote)).containsEntry("status", "OPEN");
        vote(vote, third, 0);

        // 방 멤버는 4명이지만 유권자 3명이 모두 냈으므로 닫힌다
        assertThat(row(vote)).containsEntry("status", "APPLIED");
    }

    // ---------------------------------------------------------------------------
    // 코드 리뷰어가 지적한 추가 케이스: 동시성, 유권자 1명, 재투표 변경, 영구 거절, 다른 종류 투표
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("마지막 두 명이 동시에 투표해도 경쟁 결과와 무관하게 한 번만 닫히고 적용된다(10회 반복)")
    void lastTwoCastConcurrentlyClosesExactlyOnce() throws Exception {
        for (int round = 0; round < 10; round++) {
            handler.applied.clear();
            OpenedVote vote = open();
            vote(vote, owner, 0);
            // 짝수 회차는 둘 다 같은 선택지(단독 최다 A), 홀수 회차는 서로 다른 선택지(1·1·1 동률)
            boolean tie = round % 2 == 1;
            int mateIndex = tie ? 1 : 0;
            int thirdIndex = tie ? 2 : 0;

            List<Throwable> errors = runConcurrently(
                    () -> vote(vote, mate, mateIndex),
                    () -> vote(vote, third, thirdIndex));

            // 마감 전이라 한 사람이 INVALID_STATE를 받는 일이 없어야 하지만, 받더라도 그것만 허용한다
            assertThat(errors).allSatisfy(e -> assertThat(e).isInstanceOfSatisfying(ApiException.class,
                    api -> assertThat(api.code()).isEqualTo(ErrorCode.INVALID_STATE)));
            assertThat(jdbc.queryForObject("select count(*) from ballots where vote_id = ?", Integer.class,
                    vote.voteId())).as("%d회차 표 수", round).isEqualTo(3);
            if (tie) {
                assertThat(row(vote)).as("%d회차", round).containsEntry("status", "CLOSED")
                        .containsEntry("winning_option_id", null);
                assertThat(handler.applied).as("%d회차", round).isEmpty();
            } else {
                assertThat(row(vote)).as("%d회차", round).containsEntry("status", "APPLIED")
                        .containsEntry("resolution", "MAJORITY");
                assertThat(handler.applied).as("%d회차", round).hasSize(1);
            }
        }
    }

    @Test
    @DisplayName("전원 투표 마감과 마감 시각 처리(closer.process)가 동시에 돌아도 결과는 한 번만 적용된다(10회 반복)")
    void allVotedCloseRacesWithCloserApplyingOnce() throws Exception {
        for (int round = 0; round < 10; round++) {
            clock.setRoomNow(roomId, NOW);
            handler.applied.clear();
            OpenedVote vote = open();
            vote(vote, owner, 0);
            vote(vote, mate, 0);
            // 마감 시각을 지난 시계. 마지막 표는 INVALID_STATE일 수 있고(스케줄러가 먼저 닫음), 그것만 허용한다
            passDeadline();

            List<Throwable> errors = runConcurrently(
                    () -> vote(vote, third, 0),
                    () -> closer.process(roomId));

            assertThat(errors).allSatisfy(e -> assertThat(e).isInstanceOfSatisfying(ApiException.class,
                    api -> assertThat(api.code()).isEqualTo(ErrorCode.INVALID_STATE)));
            // 경쟁 뒤에 한 번 더 처리해도 늘지 않아야 한다
            closer.process(roomId);
            assertThat(row(vote)).as("%d회차", round).containsEntry("status", "APPLIED");
            assertThat(handler.applied).as("%d회차", round).hasSize(1);
        }
    }

    @Test
    @DisplayName("유권자가 방장 1명뿐인 투표는 첫 표로 바로 닫혀 APPLIED가 된다")
    void singleEligibleMemberClosesOnFirstBallot() {
        long soloRoom = VoteRows.room(jdbc);
        long soloOwner = VoteRows.owner(jdbc, soloRoom);
        long soloMeeting = jdbc.queryForObject("insert into meetings (room_id, status, version, created_at, "
                + "updated_at) values (?, 'VOTING', 0, now(), now()) returning id", Long.class, soloRoom);
        clock.setRoomNow(soloRoom, NOW);
        OpenedVote vote = votes.open(new NewVote(soloRoom, VoteKind.MEETING_TIME, soloMeeting, null, null,
                "혼자 정하기", CLOSES, List.of(option("A"), option("B"))));
        assertThat(jdbc.queryForObject("select count(*) from vote_eligible_members where vote_id = ?",
                Integer.class, vote.voteId())).isOne();

        ballots.cast(soloRoom, vote.voteId(), soloOwner, vote.options().get(1).optionId());

        assertThat(row(vote)).containsEntry("status", "APPLIED").containsEntry("resolution", "MAJORITY");
        assertThat(handler.applied).extracting(VoteOutcome::label).containsExactly("B");
    }

    @Test
    @DisplayName("표를 바꿔도 전원 판정은 늘지 않아 OPEN을 유지하고, 마지막 표가 들어오면 바뀐 표 기준으로 당선이 정해진다")
    void changedBallotKeepsOpenAndFinalTallyUsesChangedVote() {
        OpenedVote vote = open();
        vote(vote, owner, 0);
        vote(vote, mate, 1);
        vote(vote, mate, 0); // 표 변경: 표 수는 여전히 2명(유권자 3명)
        assertThat(row(vote)).containsEntry("status", "OPEN");
        assertThat(handler.applied).isEmpty();

        vote(vote, third, 1);

        // 바뀌기 전 표였다면 B(2표)가 이겼을 것이다. 바뀐 표 기준이면 A(2표)다
        assertThat(row(vote)).containsEntry("status", "APPLIED").containsEntry("resolution", "MAJORITY");
        assertThat(handler.applied).extracting(VoteOutcome::label).containsExactly("A");
    }

    @Test
    @DisplayName("전원 투표 직후 처리기가 영구 거절(INVALID_STATE)하면 CANCELLED가 되고 cast는 예외 없이 돌아오며 처리기의 쓰기는 롤백된다")
    void permanentRejectionAfterEarlyCloseCancels() {
        OpenedVote vote = open();
        vote(vote, owner, 0);
        vote(vote, mate, 0);
        handler.failures.add(new ApiException(ErrorCode.INVALID_STATE));

        VoteResponse last = ballots.cast(roomId, vote.voteId(), third, vote.options().get(0).optionId());

        assertThat(last.status()).isEqualTo("CANCELLED");
        assertThat(row(vote)).containsEntry("status", "CANCELLED");
        assertThat(handler.applied).isEmpty();
        assertThat(jdbc.queryForObject("select name from rooms where id = ?", String.class, roomId))
                .isEqualTo("팀플");
    }

    @Test
    @DisplayName("재배분(REASSIGN) 투표도 전원 투표 시 닫히고 재배분 처리기가 마감을 미룬다")
    void reassignVoteClosesWhenAllVoted() {
        long taskId = VoteRows.task(jdbc, roomId, "발표 자료");
        Instant newDue = Instant.parse("2026-12-30T00:00:00Z");
        OpenedVote vote = votes.open(new NewVote(roomId, VoteKind.REASSIGN, taskId, null, "‘발표 자료’ 재배분",
                CLOSES, List.of(
                        new NewVote.NewOption("미루기", "POSTPONE", Map.of("newDueAt", newDue.toString())),
                        new NewVote.NewOption("넘기기", "HANDOVER", Map.of("targetMemberId", owner)))));
        vote(vote, owner, 0);
        vote(vote, mate, 0);
        assertThat(row(vote)).containsEntry("status", "OPEN");
        vote(vote, third, 0);

        assertThat(row(vote)).containsEntry("status", "APPLIED").containsEntry("resolution", "MAJORITY");
        // 재배분 처리기가 불렸다는 증거: 할 일의 마감이 투표 결과대로 바뀌었다
        assertThat(jdbc.queryForObject("select due_at from tasks where id = ?", java.sql.Timestamp.class, taskId)
                .toInstant()).isEqualTo(newDue);
        // MEETING_TIME 기록용 처리기는 불리지 않는다
        assertThat(handler.applied).isEmpty();
    }

    @Test
    @DisplayName("팀 규칙(TEAM_RULE) 투표도 전원 투표 시 닫히고 규칙 처리기가 적용을 끝낸다")
    void teamRuleVoteClosesWhenAllVoted() {
        long proposalId = VoteRows.proposal(jdbc, roomId);
        OpenedVote vote = votes.open(new NewVote(roomId, VoteKind.TEAM_RULE, null, proposalId, "규칙", CLOSES,
                List.of(new NewVote.NewOption("찬성", "ADOPT_RULE", Map.of()),
                        new NewVote.NewOption("반대", "ADOPT_RULE", Map.of()))));
        vote(vote, owner, 0);
        vote(vote, mate, 0);
        assertThat(row(vote)).containsEntry("status", "OPEN");
        vote(vote, third, 1);

        // 고충에서 나온 제안이 아니라 처리기는 아무것도 바꾸지 않지만, 투표는 APPLIED까지 가야 한다
        assertThat(row(vote)).containsEntry("status", "APPLIED").containsEntry("resolution", "MAJORITY");
        assertThat(handler.applied).isEmpty();
    }

    /** 모든 작업을 같은 순간에 출발시켜 동시에 실행하고, 각 작업이 던진 예외를 모아 돌려준다. */
    private static List<Throwable> runConcurrently(Runnable... tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.length);
        CountDownLatch ready = new CountDownLatch(tasks.length);
        CountDownLatch go = new CountDownLatch(1);
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (Runnable task : tasks) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        task.run();
                    } catch (Throwable e) {
                        errors.add(e);
                    }
                }));
            }
            ready.await();
            go.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        return errors;
    }

    private void passDeadline() {
        clock.setRoomNow(roomId, CLOSES);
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
