/*
 * 내 투표·변경(A068). 마감 전 OPEN 투표에서 유권자만 한 표를 내고 바꿀 수 있다.
 *
 * 전원 투표 즉시 마감(이슈 #147): 표를 저장한 결과 표 수가 유권자 수(투표를 열 때 고정된 스냅샷)와 같아지면
 * 마감 시각 전이어도 그 자리에서 투표를 닫는다. 단독 최다면 당선까지 정하고, 동률이면 당선 없이 CLOSED로 남아
 * 방장 결정(A069)을 기다린다. 닫힌 뒤에는 표를 바꿀 수 없다(INVALID_STATE).
 * 흐름: (1) 한 트랜잭션에서 표 저장 + 필요하면 닫기 → 커밋 → (2) 커밋 뒤에 결과 적용(VoteApplier, 별도 트랜잭션).
 * 적용이 실패해도 마감은 남고, 다음 마감 처리(VoteCloser.process)가 다시 적용한다.
 *
 * 누가 부르나: VoteController.
 * 무엇을 부르나: vote 저장소, RoomClockPort, VoteCloser, VoteApplier, VoteQueryService.
 */
package com.teamplemate.vote.service;

import com.teamplemate.shared.dto.VoteResponse;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.vote.entity.Ballot;
import com.teamplemate.vote.entity.Vote;
import com.teamplemate.vote.repository.BallotRepository;
import com.teamplemate.vote.repository.VoteEligibleMemberRepository;
import com.teamplemate.vote.repository.VoteOptionRepository;
import com.teamplemate.vote.repository.VoteRepository;
import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class BallotService {

    private final VoteRepository votes;
    private final VoteOptionRepository options;
    private final VoteEligibleMemberRepository eligible;
    private final BallotRepository ballots;
    private final RoomClockPort clock;
    private final VoteQueryService queries;
    private final VoteCloser closer;
    private final VoteApplier applier;
    private final TransactionTemplate tx;

    public BallotService(VoteRepository votes, VoteOptionRepository options, VoteEligibleMemberRepository eligible,
            BallotRepository ballots, RoomClockPort clock, VoteQueryService queries, VoteCloser closer,
            VoteApplier applier, PlatformTransactionManager transactions) {
        this.closer = closer;
        this.applier = applier;
        this.tx = new TransactionTemplate(transactions);
        this.votes = votes;
        this.options = options;
        this.eligible = eligible;
        this.ballots = ballots;
        this.clock = clock;
        this.queries = queries;
    }

    /**
     * 표를 저장하고, 유권자 전원이 냈으면 마감 시각 전이라도 닫아 결과를 적용한다(#147).
     * 저장·닫기는 한 트랜잭션, 적용은 그 커밋 뒤 별도 트랜잭션이다(VoteApplier가 자체 트랜잭션을 열기 때문).
     * 적용이 실패해도 예외를 던지지 않으므로 CLOSED로 남고 다음 VoteCloser.process에서 다시 시도한다.
     *
     * @throws ApiException RESOURCE_NOT_FOUND(이 방의 투표가 아님), FORBIDDEN(유권자 아님),
     *                      INVALID_STATE(마감), VALIDATION_ERROR(이 투표의 선택지가 아님)
     */
    public VoteResponse cast(long roomId, long voteId, long memberId, long optionId) {
        Boolean closedNow = tx.execute(status -> castAndCloseIfAllVoted(roomId, voteId, memberId, optionId));
        if (Boolean.TRUE.equals(closedNow)) {
            applier.apply(voteId);
        }
        // 닫힘·적용 이후의 상태가 응답에 반영되도록 마지막에 조회한다
        return queries.get(roomId, voteId, memberId);
    }

    /** @return 이번 표로 전원 투표가 완성되어 투표를 닫았으면 true */
    private boolean castAndCloseIfAllVoted(long roomId, long voteId, long memberId, long optionId) {
        // 행을 잠가 마감 처리와 동시에 들어온 표가 개표 뒤에 저장되지 않게 한다
        Vote vote = votes.findByIdForUpdate(voteId)
                .filter(found -> found.getRoomId() == roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!eligible.existsByVoteIdAndMemberId(voteId, memberId)) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        Instant now = clock.roomNow(roomId);
        if (!vote.isAcceptingAt(now)) {
            throw new ApiException(ErrorCode.INVALID_STATE, "마감한 투표입니다.");
        }
        if (options.findById(optionId).filter(option -> option.getVoteId() == voteId).isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "이 투표의 선택지가 아닙니다.");
        }
        ballots.findByVoteIdAndMemberId(voteId, memberId).ifPresentOrElse(
                ballot -> ballot.change(optionId, now),
                () -> ballots.save(Ballot.cast(voteId, memberId, optionId, now)));
        ballots.flush();
        // 표 수가 유권자 스냅샷 수와 같으면 전원 투표다(표 변경은 표 수를 늘리지 않는다)
        if (ballots.countByVoteId(voteId) == eligible.countByVoteId(voteId)) {
            closer.closeBecauseAllVoted(vote);
            return true;
        }
        return false;
    }
}
