package com.teamplemate.meeting.repository;

import com.teamplemate.meeting.entity.MeetingAgendaItem;
import org.springframework.data.jpa.repository.JpaRepository;

/** MeetingAgendaItem 저장소. meeting 도메인 안에서만 쓴다. */
public interface MeetingAgendaItemRepository extends JpaRepository<MeetingAgendaItem, Long> {
}
