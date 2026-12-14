/* 검토 결과 저장소. complaint 도메인의 서비스만 쓴다. */
package com.teamplemate.complaint.repository;

import com.teamplemate.complaint.entity.ProposalReview;
import com.teamplemate.complaint.entity.ProposalSource;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface ProposalReviewRepository extends JpaRepository<ProposalReview, Long> {

    /** 이 제안의 이 버전에 대한 검토 결과. */
    Optional<ProposalReview> findFirstByProposalIdAndProposalVersion(long proposalId, int proposalVersion);

    /**
     * 이 실행이 지금 버전을 쓴 제안들의 검토 결과. 최신 것부터 limit개.
     *
     * @param sources 보여 줘도 되는 제안 출처
     */
    @Query("select r from ProposalReview r, RuleProposal p where p.id = r.proposalId "
            + "and p.agentRunId = :runId and p.source in :sources order by r.id desc")
    List<ProposalReview> findByAgentRun(long runId, Collection<ProposalSource> sources, Limit limit);

    /** 이 제안이 지금까지 검토에 실패한 횟수. 다음 검토의 attempt가 된다. */
    int countByProposalIdAndPassedFalse(long proposalId);
}
