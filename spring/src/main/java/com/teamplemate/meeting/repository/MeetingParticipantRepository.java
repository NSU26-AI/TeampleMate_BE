package com.teamplemate.meeting.repository;

import com.teamplemate.meeting.entity.MeetingParticipant;
import org.springframework.data.jpa.repository.JpaRepository;

/** MeetingParticipant 저장소. meeting 도메인 안에서만 쓴다. */
public interface MeetingParticipantRepository extends JpaRepository<MeetingParticipant, Long> {
}
