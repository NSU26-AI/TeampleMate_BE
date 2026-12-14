/* 규칙 제안 저장소. complaint 도메인의 서비스만 쓴다. */
package com.teamplemate.complaint.repository;

import com.teamplemate.complaint.entity.ProposalSource;
import com.teamplemate.complaint.entity.ProposalStatus;
import com.teamplemate.complaint.entity.RuleProposal;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface RuleProposalRepository extends JpaRepository<RuleProposal, Long> {

    /**
     * 이 방의 데이터 패턴 초안 저장을 한 줄로 세운다. 트랜잭션이 끝나면 풀리는 PostgreSQL advisory lock이다.
     * 아직 없는 행은 FOR UPDATE로 잠글 수 없어서 쓴다. 숫자 두 개짜리 형태라 메시지 순번의 방 잠금과 겹치지 않는다.
     */
    @Query(value = "select 1 from pg_advisory_xact_lock(hashtext('rule_proposals.data_pattern'), "
            + "cast(:roomId as integer))", nativeQuery = true)
    int lockDataPattern(long roomId);

    /**
     * 새 데이터 패턴 초안을 막는 제안의 수. 진행 중인 것(open)과, since 뒤에 끝난 것(closed)을 센다.
     * 이 실행이 다시 쓸 수 있는 자기 REVIEW_FAILED 제안은 세지 않는다. closedAt이 없으면 updatedAt으로 본다.
     */
    @Query("select count(p) from RuleProposal p where p.roomId = :roomId "
            + "and p.source = com.teamplemate.complaint.entity.ProposalSource.DATA_PATTERN "
            + "and ((p.status in :open and not (p.agentRunId = :runId "
            + "and p.status = com.teamplemate.complaint.entity.ProposalStatus.REVIEW_FAILED)) "
            + "or (p.status in :closed and coalesce(p.closedAt, p.updatedAt) > :since))")
    long countBlockingDataPattern(long roomId, long runId, Collection<ProposalStatus> open,
            Collection<ProposalStatus> closed, Instant since);

    /** 행을 잠그고(SELECT ... FOR UPDATE) 읽는다. 트랜잭션 안에서만 부른다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from RuleProposal p where p.id = :id")
    Optional<RuleProposal> findByIdForUpdate(long id);

    /** 이 고충에서 나온 제안. 고충 하나에 제안은 하나다(uq_rule_proposals_complaint). */
    Optional<RuleProposal> findByComplaintId(long complaintId);

    /** 이 실행이 지금 버전을 쓴 제안 중 주어진 출처의 것. 데이터 패턴은 실행 하나에 하나만 만든다. */
    Optional<RuleProposal> findByAgentRunIdAndSource(long agentRunId, ProposalSource source);
}
