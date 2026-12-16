package com.teamplemate.vote.repository;

import com.teamplemate.vote.entity.Vote;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** 투표 본체 저장소. vote 도메인 안에서만 쓴다. */
public interface VoteRepository extends JpaRepository<Vote, Long> {

    Optional<Vote> findByIdAndRoomId(long id, long roomId);

    /** 표를 받거나 상태를 바꿀 때 행을 잠근다(SELECT ... FOR UPDATE). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from Vote v where v.id = :id")
    Optional<Vote> findByIdForUpdate(@Param("id") long id);

    /** 이 회의의 시간 투표 중 해당 상태인 것이 있는가. */
    boolean existsByMeetingIdAndStatusIn(long meetingId, java.util.Collection<com.teamplemate.vote.entity.VoteStatus> statuses);

    /** 방의 투표를 최신순(ID 내림차순)으로, beforeId보다 작은 것부터. */
    List<Vote> findByRoomIdAndIdLessThanOrderByIdDesc(long roomId, long beforeId, Limit limit);

    /** 방의 아직 끝나지 않은 투표(마감 전이거나 적용을 기다림). */
    @Query("select v.id from Vote v where v.roomId = :roomId and (v.status = com.teamplemate.vote.entity.VoteStatus.OPEN"
            + " or (v.status = com.teamplemate.vote.entity.VoteStatus.CLOSED and v.winningOptionId is not null))"
            + " order by v.id")
    List<Long> findPendingIds(@Param("roomId") long roomId);

    /** 처리할 투표가 있는 방. */
    @Query("select distinct v.roomId from Vote v where v.status = com.teamplemate.vote.entity.VoteStatus.OPEN"
            + " or (v.status = com.teamplemate.vote.entity.VoteStatus.CLOSED and v.winningOptionId is not null)")
    List<Long> findPendingRoomIds();

    /** 방에서 표를 받는 중(OPEN)인 투표의 마감 시각. 데모 "다음 상황으로"가 이동 목표를 고를 때 쓴다. */
    @Query("select v.closesAt from Vote v where v.roomId = :roomId"
            + " and v.status = com.teamplemate.vote.entity.VoteStatus.OPEN")
    List<Instant> findOpenClosesAt(@Param("roomId") long roomId);
}
