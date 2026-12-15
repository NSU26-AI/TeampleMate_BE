package com.teamplemate.vote.repository;

import com.teamplemate.vote.entity.Vote;
import jakarta.persistence.LockModeType;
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

    /** 방의 투표를 최신순(ID 내림차순)으로, beforeId보다 작은 것부터. */
    List<Vote> findByRoomIdAndIdLessThanOrderByIdDesc(long roomId, long beforeId, Limit limit);
}
