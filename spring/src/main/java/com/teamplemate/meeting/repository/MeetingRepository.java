package com.teamplemate.meeting.repository;

import com.teamplemate.meeting.entity.Meeting;
import com.teamplemate.meeting.entity.MeetingStatus;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Meeting 저장소. meeting 도메인 안에서만 쓴다. */
public interface MeetingRepository extends JpaRepository<Meeting, Long> {

    @Query("select m from Meeting m where m.roomId = :roomId order by m.createdAt desc, m.id desc")
    List<Meeting> firstPage(@Param("roomId") long roomId, Pageable page);

    @Query("""
            select m from Meeting m where m.roomId = :roomId
            and (m.createdAt < :createdAt or (m.createdAt = :createdAt and m.id < :id))
            order by m.createdAt desc, m.id desc
            """)
    List<Meeting> before(@Param("roomId") long roomId, @Param("createdAt") Instant createdAt,
            @Param("id") long id, Pageable page);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from Meeting m where m.id = :meetingId and m.roomId = :roomId")
    Optional<Meeting> lockForCoordination(@Param("roomId") long roomId, @Param("meetingId") long meetingId);

    /** URL의 방 ID와 회의의 방이 같을 때만 찾는다. 다른 방의 회의는 없는 것과 같게 보인다. */
    Optional<Meeting> findByIdAndRoomId(long id, long roomId);

    /**
     * 같은 방의 회의를 행 잠금으로 읽는다. 투표 생성·확정·결과 적용이 같은 회의를 동시에 바꾸지 못하게 한다.
     * 다른 방의 회의는 없는 것과 같다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from Meeting m where m.id = :meetingId and m.roomId = :roomId")
    Optional<Meeting> findForUpdate(@Param("meetingId") long meetingId, @Param("roomId") long roomId);

    /** 마지막 변경이 기준 시각보다 앞선 해당 상태의 회의. 멈춘 PROCESSING 회의를 찾는 데 쓴다. */
    List<Meeting> findByStatusAndUpdatedAtBefore(MeetingStatus status, Instant cutoff);

    /** 방의 해당 상태 회의 중 종료 시각이 [from, to] 안인 것(양 끝 포함). 출석 통계와 기여 집계의 기간 조건이다. */
    List<Meeting> findByRoomIdAndStatusAndEndsAtBetween(long roomId, MeetingStatus status, Instant from, Instant to);

    /** 방의 해당 상태 회의 중 시작 시각이 since 이후(포함)인 것. 지각 고충의 "최근 N일" 조건이다. */
    List<Meeting> findByRoomIdAndStatusAndStartsAtGreaterThanEqual(long roomId, MeetingStatus status, Instant since);

    /** 방의 해당 상태 회의 중 시작이 after 이후인 것 가운데 가장 빠른 것. 에이전트 방 상태(A090)의 "다음 회의"다. */
    Optional<Meeting> findFirstByRoomIdAndStatusAndStartsAtAfterOrderByStartsAtAsc(long roomId, MeetingStatus status,
            Instant after);

    /** 방의 해당 상태 회의 중 시작이 가장 늦은 것. 에이전트 방 상태(A090)의 "마지막 회의"다. */
    Optional<Meeting> findFirstByRoomIdAndStatusOrderByStartsAtDesc(long roomId, MeetingStatus status);
}
