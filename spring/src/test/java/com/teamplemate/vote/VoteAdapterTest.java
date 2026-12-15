/*
 * B의 투표 포트가 실제 투표를 저장하는지 확인한다. 다른 통합 테스트는 Fake를 쓰므로,
 * 실제 어댑터(트랜잭션 참여 포함)는 여기서만 고정한다.
 */
package com.teamplemate.vote;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.shared.port.OpenedVote;
import com.teamplemate.task.port.ReassignVotePort;
import com.teamplemate.task.port.ReassignVotePort.Action;
import com.teamplemate.task.port.ReassignVotePort.Option;
import com.teamplemate.vote.port.ReassignVoteAdapter;
import com.teamplemate.vote.port.RuleVoteAdapter;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@Import(PostgresTestConfig.class)
class VoteAdapterTest {

    private static final Instant CLOSES = Instant.parse("2026-12-16T00:00:00Z");

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ReassignVoteAdapter reassign;
    @Autowired
    private RuleVoteAdapter rule;
    @Autowired
    private PlatformTransactionManager transactionManager;

    private long roomId;
    private long mate;
    private long taskId;

    @BeforeEach
    void seed() {
        VoteRows.clear(jdbc);
        roomId = VoteRows.room(jdbc);
        mate = VoteRows.member(jdbc, roomId, "나영", "ACTIVE");
        VoteRows.member(jdbc, roomId, "다영", "LEFT");
        taskId = VoteRows.task(jdbc, roomId, "발표 자료");
    }

    @Test
    @DisplayName("재배분 투표는 선택지·매개변수와 활성 팀원만의 유권자 스냅샷을 남긴다")
    void reassignAdapterStoresOptionsAndActiveVoters() {
        OpenedVote vote = reassign.open(roomId, taskId, CLOSES, options());

        assertThat(vote.status()).isEqualTo("OPEN");
        assertThat(vote.closesAt()).isEqualTo(CLOSES);
        assertThat(vote.options()).extracting(OpenedVote.OpenedOption::action)
                .containsExactly("POSTPONE", "HANDOVER", "REDUCE_SCOPE");
        assertThat(jdbc.queryForObject("select title from votes where id = ?", String.class, vote.voteId()))
                .isEqualTo("‘발표 자료’ 재배분");
        assertThat(jdbc.queryForList("select member_id from vote_eligible_members where vote_id = ? order by member_id",
                Long.class, vote.voteId())).containsExactly(VoteRows.owner(jdbc, roomId), mate);
        assertThat(jdbc.queryForList("select parameters::text from vote_options where vote_id = ? order by position",
                String.class, vote.voteId()))
                .satisfiesExactly(
                        p -> assertThat(p).contains("2026-12-18T00:00:00Z"),
                        p -> assertThat(p).contains("\"targetMemberId\": " + mate),
                        p -> assertThat(p).contains("remainingStepIds").contains("초안만"));
    }

    @Test
    @DisplayName("규칙 투표의 선택지는 모두 ADOPT_RULE이다")
    void ruleAdapterStoresAdoptRuleOptions() {
        long proposalId = VoteRows.proposal(jdbc, roomId);

        OpenedVote vote = rule.open(roomId, proposalId, "회의 시작 5분 전에 알리기", List.of("찬성", "지금대로"), CLOSES);

        assertThat(vote.options()).extracting(OpenedVote.OpenedOption::action)
                .containsExactly("ADOPT_RULE", "ADOPT_RULE");
        assertThat(jdbc.queryForObject("select rule_proposal_id from votes where id = ?", Long.class, vote.voteId()))
                .isEqualTo(proposalId);
    }

    @Test
    @DisplayName("호출자 트랜잭션이 롤백되면 투표도 남지 않는다")
    void adapterJoinsCallerTransaction() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            reassign.open(roomId, taskId, CLOSES, options());
            status.setRollbackOnly();
        });

        assertThat(jdbc.queryForObject("select count(*) from votes", Integer.class)).isZero();
    }

    private ReassignVotePort.Options options() {
        return new ReassignVotePort.Options(List.of(
                new Option("미루기", Action.POSTPONE, Instant.parse("2026-12-18T00:00:00Z"), null, null, null),
                new Option("넘기기", Action.HANDOVER, null, mate, null, null),
                new Option("줄이기", Action.REDUCE_SCOPE, null, null, List.of(), List.of("초안만"))));
    }
}
