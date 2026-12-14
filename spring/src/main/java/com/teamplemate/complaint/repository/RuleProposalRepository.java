/* 규칙 제안 저장소. complaint 도메인의 서비스만 쓴다. */
package com.teamplemate.complaint.repository;

import com.teamplemate.complaint.entity.ProposalSource;
import com.teamplemate.complaint.entity.RuleProposal;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RuleProposalRepository extends JpaRepository<RuleProposal, Long> {

    /** 이 고충에서 나온 제안. 고충 하나에 제안은 하나다(uq_rule_proposals_complaint). */
    Optional<RuleProposal> findByComplaintId(long complaintId);

    /** 이 실행이 지금 버전을 쓴 제안 중 주어진 출처의 것. 데이터 패턴은 실행 하나에 하나만 만든다. */
    Optional<RuleProposal> findByAgentRunIdAndSource(long agentRunId, ProposalSource source);
}
