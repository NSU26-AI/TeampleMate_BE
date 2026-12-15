/*
 * 동률·무투표 해결(A069). CLOSED이고 당선이 없을 때 방장이 고른다. 동률은 공동 1위만 고를 수 있다.
 *
 * 누가 부르나: VoteController.
 * 무엇을 부르나: VoteCloser(마감이 지났는데 아직 OPEN이면 먼저 닫기), IdempotencyService, VoteApplier.
 *
 * 결정은 멱등 트랜잭션 안에서, 결과 적용은 그 뒤에 한다(적용은 실패해도 결정이 남아야 한다).
 */
package com.teamplemate.vote.service;

import com.teamplemate.shared.dto.VoteResponse;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.idempotency.IdempotentResponse;
import com.teamplemate.shared.port.CurrentMemberPort.CurrentMember;
import com.teamplemate.vote.entity.Vote;
import com.teamplemate.vote.entity.VoteResolution;
import com.teamplemate.vote.entity.VoteStatus;
import com.teamplemate.vote.repository.VoteRepository;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class VoteResolutionService {

    private final VoteRepository votes;
    private final VoteCloser closer;
    private final VoteApplier applier;
    private final VoteQueryService queries;
    private final IdempotencyService idempotency;

    public VoteResolutionService(VoteRepository votes, VoteCloser closer, VoteApplier applier,
            VoteQueryService queries, IdempotencyService idempotency) {
        this.votes = votes;
        this.closer = closer;
        this.applier = applier;
        this.queries = queries;
        this.idempotency = idempotency;
    }

    /**
     * @return 적용을 시도한 뒤의 투표
     * @throws ApiException FORBIDDEN(방장 아님), RESOURCE_NOT_FOUND, INVALID_STATE(결정할 상태가 아님),
     *                      VALIDATION_ERROR(고를 수 없는 선택지), IDEMPOTENCY_KEY_REUSED
     */
    public VoteResponse resolve(long roomId, long voteId, CurrentMember actor, long optionId, String key) {
        if (!actor.owner()) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        if (votes.findByIdAndRoomId(voteId, roomId).isEmpty()) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        closer.closeIfDue(voteId);

        idempotency.execute(
                idempotency.scope("member:" + actor.memberId(), "POST",
                        "/api/v1/rooms/" + roomId + "/votes/" + voteId + "/resolution"),
                key, Map.of("optionId", optionId), Long.class, () -> {
                    decide(voteId, optionId);
                    return new IdempotentResponse<>(200, voteId);
                });
        applier.apply(voteId);
        return queries.get(roomId, voteId, actor.memberId());
    }

    // 멱등 트랜잭션 안에서 부른다. 잠금 덕분에 동시에 온 두 결정 중 하나만 성공한다
    private void decide(long voteId, long optionId) {
        Vote vote = votes.findByIdForUpdate(voteId).orElseThrow();
        if (vote.getStatus() != VoteStatus.CLOSED || vote.getWinningOptionId() != null) {
            throw new ApiException(ErrorCode.INVALID_STATE, "방장이 결정할 수 있는 투표가 아닙니다.");
        }
        TallyPolicy.Tally tally = closer.tally(voteId);
        if (!tally.tiedIds().contains(optionId)) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "고를 수 없는 선택지입니다.");
        }
        vote.decide(optionId, tally.noVotes() ? VoteResolution.NO_VOTES_OWNER : VoteResolution.TIE_OWNER);
    }
}
