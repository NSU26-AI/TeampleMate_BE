package com.teamplemate.meeting.repository;

import com.teamplemate.meeting.entity.Meeting;
import com.teamplemate.meeting.entity.MeetingStatus;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/** Meeting 저장소. meeting 도메인 안에서만 쓴다. */
public interface MeetingRepository extends JpaRepository<Meeting, Long> {

    /** URL의 방 ID와 회의의 방이 같을 때만 찾는다. 다른 방의 회의는 없는 것과 같게 보인다. */
    Optional<Meeting> findByIdAndRoomId(long id, long roomId);

    /** 마지막 변경이 기준 시각보다 앞선 해당 상태의 회의. 멈춘 PROCESSING 회의를 찾는 데 쓴다. */
    List<Meeting> findByStatusAndUpdatedAtBefore(MeetingStatus status, Instant cutoff);
}
