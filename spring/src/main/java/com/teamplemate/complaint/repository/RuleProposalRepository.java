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
     * 새 데이터 패턴 초안을 막는 제안의 수. 검토를 끝내지 못한 것(unfinished)은 unfinishedSince 뒤에 쓴 것,
     * 게시를 기다리는 것(waiting)은 since 뒤에 쓴 것, 끝난 것(closed)은 since 뒤에 끝난 것만 센다.
     * 이 실행이 다시 쓸 수 있는 자기 검토 전(unfinished: DRAFT, REVIEW_FAILED) 제안은 세지 않는다.
     * draftedAt이 없으면 createdAt, closedAt이 없으면 updatedAt으로 본다.
     */
    @Query("select count(p) from RuleProposal p where p.roomId = :roomId "
            + "and p.source = com.teamplemate.complaint.entity.ProposalSource.DATA_PATTERN "
            + "and ((p.status in :unfinished and coalesce(p.draftedAt, p.createdAt) > :unfinishedSince "
            + "and p.agentRunId <> :runId) "
            + "or (p.status in :waiting and coalesce(p.draftedAt, p.createdAt) > :since) "
            + "or (p.status in :closed and coalesce(p.closedAt, p.updatedAt) > :since))")
    long countBlockingDataPattern(long roomId, long runId, Collection<ProposalStatus> unfinished,
            Instant unfinishedSince, Collection<ProposalStatus> waiting, Collection<ProposalStatus> closed,
            Instant since);

    /**
     * 주어진 제안보다 나중에 만든(ID가 큰) 데이터 패턴 제안 중 옛 제안의 게시를 막는 것의 수.
     * 게시했거나 게시를 기다리는 것, 그리고 unfinishedSince 뒤에 쓴 검토 전·실패 초안만 센다.
     * draftedAt이 없으면 createdAt으로 본다.
     */
    @Query("select count(p) from RuleProposal p where p.roomId = :roomId and p.id > :id "
            + "and p.source = com.teamplemate.complaint.entity.ProposalSource.DATA_PATTERN "
            + "and (p.status in (com.teamplemate.complaint.entity.ProposalStatus.REVIEW_PASSED, "
            + "com.teamplemate.complaint.entity.ProposalStatus.PUBLISHED) "
            + "or (p.status in (com.teamplemate.complaint.entity.ProposalStatus.DRAFT, "
            + "com.teamplemate.complaint.entity.ProposalStatus.REVIEW_FAILED) "
            + "and coalesce(p.draftedAt, p.createdAt) > :unfinishedSince))")
    long countSupersedingDataPattern(long roomId, long id, Instant unfinishedSince);

    /** 행을 잠그고(SELECT ... FOR UPDATE) 읽는다. 트랜잭션 안에서만 부른다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from RuleProposal p where p.id = :id")
    Optional<RuleProposal> findByIdForUpdate(long id);

    /** 잠금 순서(고충 -> 제안)를 지키려고, 제안 행을 읽지 않고 연결된 고충만 먼저 확인하는 값. */
    interface Link {
        /** 함께 읽는다. 읽는 값이 모두 null이면 Spring Data가 "행 없음"(빈 Optional)으로 돌려주기 때문이다. */
        Long getId();

        /** 데이터 패턴 제안이면 null. */
        Long getComplaintId();

        /** 제안의 방. */
        long getRoomId();
    }

    /** 방을 모르고 제안 ID만 아는 배치의 만료 처리에서 쓴다. 요청을 받는 API는 아래 방 조건 조회를 쓴다. */
    Optional<Link> findLinkById(long id);

    /** 이 방의 제안이면 값이 있다. */
    Optional<Link> findLinkByIdAndRoomId(long id, long roomId);

    /** 이 고충에서 나온 제안. 고충 하나에 제안은 하나다(uq_rule_proposals_complaint). */
    Optional<RuleProposal> findByComplaintId(long complaintId);

    /**
     * 이 실행이 지금 버전을 쓴 제안 중 주어진 출처의 것. 데이터 패턴은 실행 하나에 하나만 만든다.
     * 행을 잠그고 읽는다. 데이터 패턴은 잠글 고충 행이 없어, 잠그지 않으면 검토 결과 저장과 겹칠 때
     * 방금 통과한 제안을 옛 DRAFT로 알고 덮어쓴다. 트랜잭션 안에서만 부른다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<RuleProposal> findByAgentRunIdAndSource(long agentRunId, ProposalSource source);
}
