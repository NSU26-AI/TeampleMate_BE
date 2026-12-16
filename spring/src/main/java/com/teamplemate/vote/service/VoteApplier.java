/*
 * 당선이 정해진 CLOSED 투표를 한 번 적용한다.
 *
 * 누가 부르나: VoteCloser(스케줄러, 데모 시간 이동), VoteResolutionService 뒤의 컨트롤러.
 * 무엇을 부르나: 종류별 VoteResultHandler.
 *
 * 트랜잭션을 직접 여는 이유: 처리기가 실패하면 그 트랜잭션을 통째로 되돌린 다음, 별도 트랜잭션에서
 * CANCELLED를 남겨야 한다. 그래서 바깥 트랜잭션 안에서 부르면 안 된다.
 */
package com.teamplemate.vote.service;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.vote.entity.Vote;
import com.teamplemate.vote.port.VoteResultNoticePort;
import com.teamplemate.vote.entity.VoteKind;
import com.teamplemate.vote.entity.VoteOption;
import com.teamplemate.vote.entity.VoteStatus;
import com.teamplemate.vote.repository.VoteOptionRepository;
import com.teamplemate.vote.repository.VoteRepository;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class VoteApplier {

    private static final Logger log = LoggerFactory.getLogger(VoteApplier.class);

    // 다시 해도 같은 결과가 나오는 거절. 나머지(연동 미완성 503, DB 오류 등)는 다음 회차에 다시 시도한다
    private static final EnumSet<ErrorCode> IMPOSSIBLE = EnumSet.of(ErrorCode.VALIDATION_ERROR,
            ErrorCode.INVALID_STATE, ErrorCode.RESOURCE_NOT_FOUND);

    private final VoteRepository votes;
    private final VoteOptionRepository options;
    // 처리기가 투표를 만드는 서비스에 의존해도 순환이 생기지 않게 쓸 때 꺼낸다
    private final ObjectProvider<VoteResultHandler> handlers;
    private final VoteResultNoticePort notices;
    private final TransactionTemplate tx;

    public VoteApplier(VoteRepository votes, VoteOptionRepository options, ObjectProvider<VoteResultHandler> handlers,
            VoteResultNoticePort notices, PlatformTransactionManager transactions) {
        this.notices = notices;
        this.votes = votes;
        this.options = options;
        this.handlers = handlers;
        this.tx = new TransactionTemplate(transactions);
    }

    /** 적용할 것이 없거나 이미 끝난 투표면 아무것도 하지 않는다. 예외를 밖으로 던지지 않는다. */
    public void apply(long voteId) {
        try {
            tx.executeWithoutResult(status -> applyLocked(voteId));
        } catch (ApiException e) {
            if (IMPOSSIBLE.contains(e.code())) {
                log.warn("투표 결과를 적용할 수 없어 취소: voteId={}, code={}", voteId, e.code());
                // 상태가 CLOSED일 때만 취소하므로 취소 알림도 한 번만 나간다(다시 불려도 이미 CANCELLED).
                // 알림은 취소와 같은 트랜잭션이라 둘 중 하나만 남지 않는다(이슈 #149, 재배분 투표만)
                tx.executeWithoutResult(status -> votes.findByIdForUpdate(voteId)
                        .filter(vote -> vote.getStatus() == VoteStatus.CLOSED)
                        .ifPresent(vote -> {
                            vote.cancel();
                            if (vote.getKind() == VoteKind.REASSIGN) {
                                notices.reassignCancelled(vote.getRoomId());
                            }
                        }));
            } else {
                log.warn("투표 결과 적용 실패, 다시 시도: voteId={}, code={}", voteId, e.code());
            }
        } catch (RuntimeException e) {
            // 메시지에 민감한 글이 섞일 수 있어 클래스만 남긴다
            log.warn("투표 결과 적용 실패, 다시 시도: voteId={}, 예외={}", voteId, e.getClass().getName());
        }
    }

    private void applyLocked(long voteId) {
        // 행 잠금으로 동시에 온 처리도 한 번만 적용된다
        Vote vote = votes.findByIdForUpdate(voteId).orElse(null);
        if (vote == null || vote.getStatus() != VoteStatus.CLOSED || vote.getWinningOptionId() == null) {
            return;
        }
        VoteResultHandler handler = handlerFor(vote.getKind());
        if (handler == null) {
            return;
        }
        VoteOption winner = options.findById(vote.getWinningOptionId()).orElseThrow();
        handler.apply(new VoteOutcome(vote.getId(), vote.getRoomId(), vote.getMeetingId(), vote.getTaskId(), vote.getRuleProposalId(),
                winner.getAction(), winner.getLabel(), winner.getParameters()));
        vote.applied();
        // 재배분 투표만 결과를 팀 대화에 알린다(회의·규칙 투표는 각자 흐름이 있다). applied() 전이와 같은
        // 트랜잭션이고 CLOSED 상태에서만 여기까지 오므로, 같은 투표에 알림은 한 번만 나간다
        if (vote.getKind() == VoteKind.REASSIGN) {
            notices.reassignApplied(vote.getRoomId(), winner.getLabel());
        }
    }

    private VoteResultHandler handlerFor(VoteKind kind) {
        Map<VoteKind, VoteResultHandler> byKind = new EnumMap<>(VoteKind.class);
        List<VoteResultHandler> found = handlers.orderedStream().toList();
        for (VoteResultHandler handler : found) {
            if (byKind.put(handler.kind(), handler) != null) {
                throw new IllegalStateException("결과 처리기가 둘 이상입니다: " + handler.kind());
            }
        }
        return byKind.get(kind);
    }
}
