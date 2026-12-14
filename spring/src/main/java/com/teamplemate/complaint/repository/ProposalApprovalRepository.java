/* 게시 동의 저장소. complaint 도메인의 서비스만 쓴다. */
package com.teamplemate.complaint.repository;

import com.teamplemate.complaint.entity.ApprovalStatus;
import com.teamplemate.complaint.entity.ProposalApproval;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface ProposalApprovalRepository extends JpaRepository<ProposalApproval, Long> {

    /** 행을 잠그기 전에 어느 제안의 누구 카드인지만 읽는 값. 엔티티를 읽지 않아야 잠근 뒤 최신 값을 읽는다. */
    interface Ref {
        long getProposalId();

        long getReporterMemberId();
    }

    Optional<Ref> findRefById(long id);

    /** 행을 잠그고(SELECT ... FOR UPDATE) 읽는다. 트랜잭션 안에서만 부른다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from ProposalApproval a where a.id = :id")
    Optional<ProposalApproval> findByIdForUpdate(long id);

    /** 이 제안의 이 버전에 대한 동의 요청. 버전 하나에 하나다(uq_proposal_approvals_version). */
    Optional<ProposalApproval> findByProposalIdAndProposalVersion(long proposalId, int proposalVersion);

    /** 제안에 걸린 해당 상태의 동의 요청 중 가장 최근 것. */
    Optional<ProposalApproval> findFirstByProposalIdAndStatusOrderByIdDesc(long proposalId, ApprovalStatus status);
}
