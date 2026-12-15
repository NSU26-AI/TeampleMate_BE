package com.teamplemate.meeting.repository;

import com.teamplemate.meeting.entity.Decision;
import com.teamplemate.meeting.entity.DecisionStatus;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Decision 저장소. meeting 도메인 안에서만 쓴다. */
public interface DecisionRepository extends JpaRepository<Decision, Long> {

    /** 이 회의의 결정을 만든 순서(id 오름차순)로 돌려준다. */
    List<Decision> findByMeetingIdOrderById(long meetingId);

    /**
     * 방의 확정된 회의록 결정 중 해당 상태인 것(만든 순서). 초안(미확정)과 다른 방의 결정은 빠진다.
     * 회의 확정(A042)이 보류(DEFERRED)된 결정을 안건으로 가져올 때 쓴다.
     */
    @Query("select d from Decision d where d.confirmed = true and d.status = :status and d.meetingId in "
            + "(select m.id from Meeting m where m.roomId = :roomId) order by d.id")
    List<Decision> findConfirmedByRoomAndStatus(@Param("roomId") long roomId, @Param("status") DecisionStatus status);
}
