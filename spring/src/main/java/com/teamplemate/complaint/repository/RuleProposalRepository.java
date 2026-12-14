/* 규칙 제안 저장소. complaint 도메인의 서비스만 쓴다. */
package com.teamplemate.complaint.repository;

import com.teamplemate.complaint.entity.ProposalSource;
import com.teamplemate.complaint.entity.RuleProposal;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface RuleProposalRepository extends JpaRepository<RuleProposal, Long> {

    /** 행을 잠그고(SELECT ... FOR UPDATE) 읽는다. 트랜잭션 안에서만 부른다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from RuleProposal p where p.id = :id")
    Optional<RuleProposal> findByIdForUpdate(long id);

    /** 이 고충에서 나온 제안. 고충 하나에 제안은 하나다(uq_rule_proposals_complaint). */
    Optional<RuleProposal> findByComplaintId(long complaintId);

    /** 이 실행이 지금 버전을 쓴 제안 중 주어진 출처의 것. 데이터 패턴은 실행 하나에 하나만 만든다. */
    Optional<RuleProposal> findByAgentRunIdAndSource(long agentRunId, ProposalSource source);
}
