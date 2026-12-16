/*
 * 투표를 닫고, 당선이 정해진 투표를 적용한다. 닫는 경우는 두 가지다.
 *  1) 마감 시각이 지났을 때(closeIfDue)
 *  2) 유권자 전원이 투표했을 때(closeBecauseAllVoted, 이슈 #147). 마감 시각 전이어도 마지막 표를 내는 순간 닫는다.
 *
 * 누가 부르나: VoteCloseScheduler(1분), DemoAdvanceService(시간 이동 직후), VoteResolutionService(닫기만),
 *             BallotService(전원 투표 닫기. 적용은 BallotService가 커밋 뒤에 VoteApplier로 따로 부른다).
 * 무엇을 부르나: TallyPolicy, VoteApplier, RoomClockPort.
 *
 * 닫기와 적용은 서로 다른 트랜잭션이다. 적용이 실패해도 마감은 남아야 한다.
 */
package com.teamplemate.vote.service;

import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.vote.entity.Ballot;
import com.teamplemate.vote.entity.Vote;
import com.teamplemate.vote.entity.VoteOption;
import com.teamplemate.vote.entity.VoteResolution;
import com.teamplemate.vote.entity.VoteStatus;
import com.teamplemate.vote.repository.BallotRepository;
import com.teamplemate.vote.repository.VoteOptionRepository;
import com.teamplemate.vote.repository.VoteRepository;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class VoteCloser {

    private static final Logger log = LoggerFactory.getLogger(VoteCloser.class);

    private final VoteRepository votes;
    private final VoteOptionRepository options;
    private final BallotRepository ballots;
    private final TallyPolicy tallyPolicy;
    private final RoomClockPort clock;
    private final VoteApplier applier;
    private final TransactionTemplate tx;

    public VoteCloser(VoteRepository votes, VoteOptionRepository options, BallotRepository ballots,
            TallyPolicy tallyPolicy, RoomClockPort clock, VoteApplier applier,
            PlatformTransactionManager transactions) {
        this.votes = votes;
        this.options = options;
        this.ballots = ballots;
        this.tallyPolicy = tallyPolicy;
        this.clock = clock;
        this.applier = applier;
        this.tx = new TransactionTemplate(transactions);
    }

    /** 모든 방의 끝나지 않은 투표를 처리한다. */
    public void processAll() {
        votes.findPendingRoomIds().forEach(this::process);
    }

    /** 한 방의 끝나지 않은 투표를 처리한다. 한 투표의 실패가 다른 투표를 막지 않는다. */
    public void process(long roomId) {
        for (long voteId : votes.findPendingIds(roomId)) {
            try {
                closeIfDue(voteId);
                applier.apply(voteId);
            } catch (RuntimeException e) {
                log.warn("투표 마감 처리 실패: voteId={}, 예외={}", voteId, e.getClass().getName());
            }
        }
    }

    /** 마감 시각이 지난 OPEN 투표를 닫는다. 단독 최다면 바로 당선을 정한다. */
    public void closeIfDue(long voteId) {
        tx.executeWithoutResult(status -> {
            Vote vote = votes.findByIdForUpdate(voteId).orElseThrow();
            Instant now = clock.roomNow(vote.getRoomId());
            if (vote.getStatus() != VoteStatus.OPEN || vote.isAcceptingAt(now)) {
                return;
            }
            closeAndDecide(vote);
        });
    }

    /**
     * 유권자 전원이 투표해 마감 시각 전에 닫는다(#147). 호출자의 트랜잭션에서, 행을 잠근 OPEN 투표에 부른다.
     * 마감 시각 마감과 같은 방식으로 단독 최다면 MAJORITY로 당선을 정하고, 동률이면 CLOSED로 남겨 방장 결정(A069)을 기다린다.
     * 적용(apply)은 여기서 하지 않는다. 적용은 자체 트랜잭션이라 호출자가 커밋한 뒤에 따로 불러야 한다.
     */
    public void closeBecauseAllVoted(Vote vote) {
        if (vote.getStatus() == VoteStatus.OPEN) {
            closeAndDecide(vote);
        }
    }

    // 닫고 개표해 단독 최다면 당선을 정한다. 마감 시각 마감과 전원 투표 마감이 함께 쓴다
    private void closeAndDecide(Vote vote) {
        vote.close();
        Long winner = tally(vote.getId()).winnerId();
        if (winner != null) {
            vote.decide(winner, VoteResolution.MAJORITY);
        }
    }

    /** 현재 표를 센다. 호출자의 트랜잭션에서 부른다. */
    public TallyPolicy.Tally tally(long voteId) {
        List<Long> optionIds = options.findByVoteIdInOrderByPositionAscIdAsc(List.of(voteId)).stream()
                .map(VoteOption::getId)
                .toList();
        Map<Long, Integer> counts = ballots.findByVoteIdIn(List.of(voteId)).stream()
                .collect(Collectors.toMap(Ballot::getOptionId, ballot -> 1, Integer::sum));
        return tallyPolicy.tally(optionIds, counts);
    }
}
