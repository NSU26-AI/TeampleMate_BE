/* 검토 결과 저장소. complaint 도메인의 서비스만 쓴다. */
package com.teamplemate.complaint.repository;

import com.teamplemate.complaint.entity.ProposalReview;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ProposalReviewRepository extends JpaRepository<ProposalReview, Long> {

    /** 이 제안의 이 버전에 대한 검토 결과. */
    Optional<ProposalReview> findFirstByProposalIdAndProposalVersion(long proposalId, int proposalVersion);

    /** 이 제안이 지금까지 검토에 실패한 횟수. 다음 검토의 attempt가 된다. */
    int countByProposalIdAndPassedFalse(long proposalId);
}
