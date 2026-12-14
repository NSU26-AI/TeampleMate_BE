/* 검토 결과 저장소. complaint 도메인의 서비스만 쓴다. */
package com.teamplemate.complaint.repository;

import com.teamplemate.complaint.entity.ProposalReview;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ProposalReviewRepository extends JpaRepository<ProposalReview, Long> {
}
