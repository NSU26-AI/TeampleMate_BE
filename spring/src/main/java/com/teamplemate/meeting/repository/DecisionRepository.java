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
     * 방의 확정된 회의록에 있는 해당 상태 결정을 id 오름차순으로 돌려준다.
     * 초안(confirmed=false) 결정은 사람이 아직 검토하지 않았으므로 뺀다. 다른 방 회의의 결정도 뺀다.
     */
    @Query("""
            SELECT d FROM Decision d
            WHERE d.confirmed = true AND d.status = :status
              AND d.meetingId IN (SELECT m.id FROM Meeting m WHERE m.roomId = :roomId)
            ORDER BY d.id
            """)
    List<Decision> findConfirmedByRoomAndStatus(@Param("roomId") long roomId, @Param("status") DecisionStatus status);
}
