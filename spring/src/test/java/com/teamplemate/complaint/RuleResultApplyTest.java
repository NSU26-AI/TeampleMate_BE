/* 규칙 투표 결과 적용(F-13): 고충을 끝내고 결과를 말한 사람에게만 1:1로 알린다. */
package com.teamplemate.complaint;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.shared.port.OpenedVote;
import com.teamplemate.vote.VoteRows;
import com.teamplemate.vote.port.RuleVoteAdapter;
import com.teamplemate.vote.service.BallotService;
import com.teamplemate.vote.service.VoteCloser;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = "teamplemate.vote.close-cron=-")
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class RuleResultApplyTest {

    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");
    private static final Instant CLOSES = Instant.parse("2026-12-16T00:00:00Z");

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private RuleVoteAdapter adapter;
    @Autowired
    private BallotService ballots;
    @Autowired
    private VoteCloser closer;
    @Autowired
    private FakeRoomClockPort clock;

    private long roomId;
    private long reporter;

    @BeforeEach
    void seed() {
        VoteRows.clear(jdbc);
        clock.clear();
        roomId = VoteRows.room(jdbc);
        reporter = VoteRows.member(jdbc, roomId, "나영", "ACTIVE");
        clock.setRoomNow(roomId, NOW);
    }

    @Test
    @DisplayName("채택된 규칙은 고충을 RESOLVED로 만들고 제보자에게만 알린다")
    void adoptedRuleResolvesComplaintAndNotifiesReporterOnly() {
        long proposalId = VoteRows.proposal(jdbc, roomId);
        long complaintId = publishedComplaint(proposalId);

        decide(proposalId);

        assertThat(jdbc.queryForObject("select status from complaints where id = ?", String.class, complaintId))
                .isEqualTo("RESOLVED");
        List<Map<String, Object>> notices = jdbc.queryForList(
                "select visibility, private_member_id, sender_kind, body from messages where kind = 'PRIVATE_REPLY'");
        assertThat(notices).singleElement().satisfies(notice -> {
            assertThat(notice).containsEntry("visibility", "PRIVATE").containsEntry("private_member_id", reporter)
                    .containsEntry("sender_kind", "AGENT");
            assertThat((String) notice.get("body")).isEqualTo("투표가 끝났어요. 채택된 규칙: ‘5분 전 알림’");
        });
        assertThat(jdbc.queryForObject("select count(*) from messages where visibility = 'TEAM'", Integer.class))
                .isZero();
    }

    @Test
    @DisplayName("데이터 패턴에서 나온 규칙은 알릴 사람이 없다")
    void dataPatternProposalSendsNothing() {
        long proposalId = VoteRows.proposal(jdbc, roomId);

        decide(proposalId);

        assertThat(jdbc.queryForObject("select count(*) from messages", Integer.class)).isZero();
    }

    private void decide(long proposalId) {
        OpenedVote vote = adapter.open(roomId, proposalId, "회의 규칙", List.of("5분 전 알림", "지금대로"), CLOSES);
        ballots.cast(roomId, vote.voteId(), reporter, vote.options().getFirst().optionId());
        clock.setRoomNow(roomId, CLOSES);
        closer.process(roomId);
        assertThat(jdbc.queryForObject("select status from votes where id = ?", String.class, vote.voteId()))
                .isEqualTo("APPLIED");
    }

    private long publishedComplaint(long proposalId) {
        long messageId = jdbc.queryForObject("insert into messages (room_id, sequence, visibility, "
                + "private_member_id, sender_member_id, sender_kind, kind, body, created_at, updated_at) "
                + "values (?, 1, 'PRIVATE', ?, ?, 'MEMBER', 'CHAT', '원문', now(), now()) returning id",
                Long.class, roomId, reporter, reporter);
        long complaintId = jdbc.queryForObject("insert into complaints (room_id, reporter_member_id, "
                + "source_message_id, status, rule_proposal_id, created_at, updated_at) "
                + "values (?, ?, ?, 'PUBLISHED', ?, now(), now()) returning id", Long.class, roomId, reporter,
                messageId, proposalId);
        jdbc.update("update rule_proposals set source = 'COMPLAINT', complaint_id = ? where id = ?", complaintId,
                proposalId);
        return complaintId;
    }
}
