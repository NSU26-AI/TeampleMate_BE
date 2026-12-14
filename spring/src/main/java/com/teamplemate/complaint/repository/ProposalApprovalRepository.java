/* 게시 동의 저장소. complaint 도메인의 서비스만 쓴다. */
package com.teamplemate.complaint.repository;

import com.teamplemate.complaint.entity.ApprovalStatus;
import com.teamplemate.complaint.entity.ProposalApproval;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ProposalApprovalRepository extends JpaRepository<ProposalApproval, Long> {

    /** 제안에 걸린 해당 상태의 동의 요청 중 가장 최근 것. */
    Optional<ProposalApproval> findFirstByProposalIdAndStatusOrderByIdDesc(long proposalId, ApprovalStatus status);
}
