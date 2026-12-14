/* 규칙 제안 저장소. complaint 도메인의 서비스만 쓴다. */
package com.teamplemate.complaint.repository;

import com.teamplemate.complaint.entity.RuleProposal;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RuleProposalRepository extends JpaRepository<RuleProposal, Long> {
}
