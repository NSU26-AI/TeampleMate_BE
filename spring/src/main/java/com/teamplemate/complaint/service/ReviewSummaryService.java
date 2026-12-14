/*
 * 실행이 쓴 규칙 초안의 검토 결과를 판단 기록용으로 요약한다(agentrun의 ReviewSummaryPort 구현).
 *
 * 누가 부르나: agentrun의 TraceQueryService(포트를 거친다).
 * 무엇을 부르나: ProposalReviewRepository.
 *
 * 지키는 규칙: 팀이 보는 기록에는 고충에서 나온 제안을 담지 않는다(CLAUDE.md 7절, openapi Trace).
 */
package com.teamplemate.complaint.service;

import com.teamplemate.agentrun.dto.ReviewSummary;
import com.teamplemate.agentrun.service.ReviewSummaryPort;
import com.teamplemate.complaint.entity.ProposalSource;
import com.teamplemate.complaint.repository.ProposalReviewRepository;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReviewSummaryService implements ReviewSummaryPort {

    private final ProposalReviewRepository reviews;

    public ReviewSummaryService(ProposalReviewRepository reviews) {
        this.reviews = reviews;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<ReviewSummary> latestForRun(long runId, boolean teamView) {
        Set<ProposalSource> visible = teamView
                ? EnumSet.of(ProposalSource.DATA_PATTERN)
                : EnumSet.allOf(ProposalSource.class);
        return reviews.findByAgentRun(runId, visible, Limit.of(1)).stream()
                .findFirst()
                // 실패 사유가 여러 개여도 첫 번째만 보여 준다. 통과한 검토는 사유가 없다
                .map(review -> new ReviewSummary(review.isPassed(), review.isPassed()
                        ? null
                        : review.getFailureReasons().stream().findFirst().orElse(null)));
    }
}
