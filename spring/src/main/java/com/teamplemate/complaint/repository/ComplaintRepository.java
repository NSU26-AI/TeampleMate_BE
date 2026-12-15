/* 고충 저장소. complaint 도메인의 서비스만 쓴다. */
package com.teamplemate.complaint.repository;

import com.teamplemate.complaint.entity.Complaint;
import com.teamplemate.complaint.entity.ComplaintStatus;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface ComplaintRepository extends JpaRepository<Complaint, Long> {

    /** 이 방에서 한 제보자의 고충을 최신순으로 읽는다. */
    List<Complaint> findByRoomIdAndReporterMemberIdOrderByCreatedAtDescIdDesc(long roomId, long reporterMemberId);

    /**
     * 이 방에서 아직 분류하지 않은(유형이 없는) 고충 중 cutoff까지(같은 시각 포함) 접수한 것을 접수 순서로 읽는다.
     * 상태는 RECEIVED를 넘긴다.
     */
    List<Complaint> findByRoomIdAndStatusAndCategoryIsNullAndCreatedAtLessThanEqualOrderById(
            long roomId, ComplaintStatus status, Instant cutoff);

    /** 위와 같되 분류를 마친(유형이 있는) 고충을 읽는다. 처리 실행을 만들 대상이다. */
    List<Complaint> findByRoomIdAndStatusAndCategoryIsNotNullAndCreatedAtLessThanEqualOrderById(
            long roomId, ComplaintStatus status, Instant cutoff);

    /** 이 방에서 주어진 상태들의 고충을 접수 순서로 읽는다. */
    List<Complaint> findByRoomIdAndStatusInOrderById(long roomId, Collection<ComplaintStatus> statuses);

    /** 행을 잠그고(SELECT ... FOR UPDATE) 읽는다. 트랜잭션 안에서만 부른다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from Complaint c where c.id = :id")
    Optional<Complaint> findByIdForUpdate(long id);
}
