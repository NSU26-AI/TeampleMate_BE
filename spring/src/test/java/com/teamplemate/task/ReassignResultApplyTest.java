/* 재배분 투표 결과가 할 일에 적용되는 것(F-11)을 투표 생성부터 마감까지 통째로 확인한다. */
package com.teamplemate.task;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.shared.port.OpenedVote;
import com.teamplemate.task.port.AssigneeCandidatePort.AssigneeProfile;
import com.teamplemate.task.port.FakeAssigneeCandidatePort;
import com.teamplemate.task.port.ReassignVotePort;
import com.teamplemate.task.port.ReassignVotePort.Action;
import com.teamplemate.task.service.TaskAssignmentService;
import com.teamplemate.vote.VoteRows;
import com.teamplemate.vote.port.ReassignVoteAdapter;
import com.teamplemate.vote.service.BallotService;
import com.teamplemate.vote.service.VoteApplier;
import com.teamplemate.vote.service.VoteCloser;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = "teamplemate.vote.close-cron=-")
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class ReassignResultApplyTest {

    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");
    private static final Instant DUE = Instant.parse("2026-12-17T00:00:00Z");
    private static final Instant NEW_DUE = Instant.parse("2026-12-19T00:00:00Z");
    private static final Instant CLOSES = Instant.parse("2026-12-15T12:00:00Z");

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ReassignVoteAdapter adapter;
    @Autowired
    private BallotService ballots;
    @Autowired
    private VoteCloser closer;
    @Autowired
    private VoteApplier applier;
    @Autowired
    private TaskAssignmentService assignments;
    @Autowired
    private FakeAssigneeCandidatePort candidates;
    @Autowired
    private FakeRoomClockPort clock;

    private long roomId;
    private long owner;
    private long mate;
    private long taskId;
    private long stepId;

    @BeforeEach
    void seed() {
        VoteRows.clear(jdbc);
        clock.clear();
        candidates.clear();
        roomId = VoteRows.room(jdbc);
        owner = VoteRows.owner(jdbc, roomId);
        mate = VoteRows.member(jdbc, roomId, "나영", "ACTIVE");
        clock.setRoomNow(roomId, NOW);
        clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
        candidates.setProfiles(roomId, List.of(new AssigneeProfile(owner, Set.of(), 300, false),
                new AssigneeProfile(mate, Set.of(), 300, false)));
        taskId = VoteRows.task(jdbc, roomId, "발표 자료");
        jdbc.update("update tasks set due_at = ? where id = ?", Timestamp.from(DUE), taskId);
        stepId = jdbc.queryForObject("select id from task_steps where task_id = ?", Long.class, taskId);
        long offer = Long.parseLong(assignments.proposeDirect(roomId, taskId, owner, "시드", false).id());
        assignments.respond(roomId, taskId, offer, owner, true, null);
    }

    @Test
    @DisplayName("마감 미루기가 뽑히면 마감이 바뀌고 이력이 남는다")
    void postponeMovesDueDateAndRecordsEvent() {
        choose(Action.POSTPONE);

        assertThat(dueAt()).isEqualTo(NEW_DUE);
        assertThat(count("task_events", "kind = 'DUE_CHANGED'")).isEqualTo(1);
    }

    @Test
    @DisplayName("넘기기가 뽑히면 새 담당 제안만 만들고 수락 전까지 기존 담당자를 유지한다")
    void handoverOffersTargetAndKeepsCurrentAssignee() {
        long before = currentAssignment();

        choose(Action.HANDOVER);

        assertThat(count("task_assignments", "status = 'PROPOSED' and member_id = " + mate)).isEqualTo(1);
        assertThat(currentAssignment()).isEqualTo(before);
    }

    @Test
    @DisplayName("범위 줄이기가 뽑히면 남길 단계와 새 단계만 남는다")
    void reduceScopeKeepsChosenStepsAndAddsNew() {
        jdbc.update("insert into task_steps (task_id, text, position, created_at, updated_at) "
                + "values (?, '뺄 단계', 1, now(), now())", taskId);

        choose(Action.REDUCE_SCOPE);

        assertThat(jdbc.queryForList("select text from task_steps where task_id = ? order by position", String.class,
                taskId)).containsExactly("초안", "핵심만");
        assertThat(count("task_events", "kind = 'EDITED'")).isEqualTo(1);
    }

    @Test
    @DisplayName("투표 중에 할 일이 끝나면 결과는 CANCELLED이고 할 일은 그대로다")
    void doneTaskRejectsResult() {
        OpenedVote vote = open();
        cast(vote, Action.POSTPONE);
        jdbc.update("update tasks set status = 'DONE' where id = ?", taskId);

        pass();

        assertThat(status(vote)).isEqualTo("CANCELLED");
        assertThat(dueAt()).isEqualTo(DUE);
    }

    @Test
    @DisplayName("투표가 끝났을 때 새 마감이 이미 지났으면 과거 마감을 넣지 않고 취소한다")
    void pastNewDueDateIsRejected() {
        // 지금 마감(1시간 뒤)보다는 늦지만 투표 마감(12시간 뒤)보다는 이른 새 마감
        Instant soon = NOW.plusSeconds(3600);
        jdbc.update("update tasks set due_at = ? where id = ?", Timestamp.from(soon), taskId);
        OpenedVote vote = adapter.open(roomId, taskId, CLOSES, new ReassignVotePort.Options(List.of(
                new ReassignVotePort.Option("미루기", Action.POSTPONE, NOW.plusSeconds(7200), null, null, null),
                new ReassignVotePort.Option("넘기기", Action.HANDOVER, null, mate, null, null),
                new ReassignVotePort.Option("줄이기", Action.REDUCE_SCOPE, null, null, List.of(stepId), List.of()))));
        cast(vote, Action.POSTPONE);

        pass();

        assertThat(status(vote)).isEqualTo("CANCELLED");
        assertThat(dueAt()).isEqualTo(soon);
    }

    // ---------------------------------------------------------------- 결과 알림(이슈 #149)
    // 재배분 투표는 조용히 적용되거나 취소되면 팀이 결과를 알 수 없다. 팀 대화에 SUMMARY 메시지로 남긴다

    @Test
    @DisplayName("재배분 투표 결과를 적용하면 당선 선택지를 담은 SUMMARY 메시지가 한 건 남고, 다시 적용해도 늘지 않는다")
    void appliedResultIsAnnouncedOnce() {
        OpenedVote vote = open();
        cast(vote, Action.POSTPONE);
        pass();

        assertThat(summaries()).containsExactly("재배분 투표 결과: '미루기'(으)로 정해서 적용했어요.");
        assertThat(jdbc.queryForObject("select sender_kind from messages where kind = 'SUMMARY' and room_id = ?",
                String.class, roomId)).isEqualTo("AGENT");

        // 이미 APPLIED라 다시 불려도 아무 일도 하지 않는다
        applier.apply(vote.voteId());
        closer.process(roomId);
        assertThat(summaries()).hasSize(1);
    }

    @Test
    @DisplayName("적용할 수 없어 취소하면 취소 안내 메시지가 한 건 남고(사유 코드 없음), 다시 apply해도 늘지 않는다")
    void cancelledResultIsAnnouncedOnce() {
        OpenedVote vote = open();
        cast(vote, Action.POSTPONE);
        jdbc.update("update tasks set status = 'DONE' where id = ?", taskId);
        pass();

        assertThat(status(vote)).isEqualTo("CANCELLED");
        assertThat(summaries()).containsExactly(
                "재배분 투표 결과를 적용하지 못해 취소했어요. 투표 사이에 할 일이 바뀌었을 수 있어요.");

        applier.apply(vote.voteId());
        assertThat(summaries()).hasSize(1);
    }

    private List<String> summaries() {
        return jdbc.queryForList("select body from messages where kind = 'SUMMARY' and room_id = ? order by id",
                String.class, roomId);
    }

    private void choose(Action action) {
        OpenedVote vote = open();
        cast(vote, action);
        pass();
        assertThat(status(vote)).isEqualTo("APPLIED");
    }

    private OpenedVote open() {
        return adapter.open(roomId, taskId, CLOSES, new ReassignVotePort.Options(List.of(
                new ReassignVotePort.Option("미루기", Action.POSTPONE, NEW_DUE, null, null, null),
                new ReassignVotePort.Option("넘기기", Action.HANDOVER, null, mate, null, null),
                new ReassignVotePort.Option("줄이기", Action.REDUCE_SCOPE, null, null, List.of(stepId),
                        List.of("핵심만")))));
    }

    private void cast(OpenedVote vote, Action action) {
        long optionId = vote.options().stream().filter(o -> o.action().equals(action.name())).findFirst()
                .orElseThrow().optionId();
        ballots.cast(roomId, vote.voteId(), mate, optionId);
    }

    private void pass() {
        clock.setRoomNow(roomId, CLOSES);
        closer.process(roomId);
    }

    private String status(OpenedVote vote) {
        return jdbc.queryForObject("select status from votes where id = ?", String.class, vote.voteId());
    }

    private Instant dueAt() {
        return jdbc.queryForObject("select due_at from tasks where id = ?", Timestamp.class, taskId).toInstant();
    }

    private long currentAssignment() {
        return jdbc.queryForObject("select current_assignment_id from tasks where id = ?", Long.class, taskId);
    }

    private int count(String table, String where) {
        return jdbc.queryForObject("select count(*) from " + table + " where " + where, Integer.class);
    }
}
