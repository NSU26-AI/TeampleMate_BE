package com.teamplemate.meeting.repository;

import com.teamplemate.meeting.entity.MeetingAgendaItem;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

/** MeetingAgendaItem 저장소. meeting 도메인 안에서만 쓴다. */
public interface MeetingAgendaItemRepository extends JpaRepository<MeetingAgendaItem, Long> {

    List<MeetingAgendaItem> findByMeetingIdOrderByPosition(long meetingId);

    List<MeetingAgendaItem> findByMeetingIdInOrderByMeetingIdAscPositionAscIdAsc(java.util.Collection<Long> meetingIds);

    /** 안건 전체 교체용. 바로 실행되는 벌크 삭제라, 뒤이은 INSERT보다 먼저 DB에 반영된다. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("delete from MeetingAgendaItem i where i.meetingId = :meetingId")
    void deleteAllByMeetingId(long meetingId);
}
