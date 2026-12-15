/*
 * 내 투표·변경(A068). 마감 전 OPEN 투표에서 유권자만 한 표를 내고 바꿀 수 있다.
 *
 * 누가 부르나: VoteController.
 * 무엇을 부르나: vote 저장소, RoomClockPort, VoteQueryService.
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
import org.springframework.transaction.annotation.Transactional;

@Service
public class BallotService {

    private final VoteRepository votes;
    private final VoteOptionRepository options;
    private final VoteEligibleMemberRepository eligible;
    private final BallotRepository ballots;
    private final RoomClockPort clock;
    private final VoteQueryService queries;

    public BallotService(VoteRepository votes, VoteOptionRepository options, VoteEligibleMemberRepository eligible,
            BallotRepository ballots, RoomClockPort clock, VoteQueryService queries) {
        this.votes = votes;
        this.options = options;
        this.eligible = eligible;
        this.ballots = ballots;
        this.clock = clock;
        this.queries = queries;
    }

    /**
     * @throws ApiException RESOURCE_NOT_FOUND(이 방의 투표가 아님), FORBIDDEN(유권자 아님),
     *                      INVALID_STATE(마감), VALIDATION_ERROR(이 투표의 선택지가 아님)
     */
    @Transactional
    public VoteResponse cast(long roomId, long voteId, long memberId, long optionId) {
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
        return queries.get(roomId, voteId, memberId);
    }
}
