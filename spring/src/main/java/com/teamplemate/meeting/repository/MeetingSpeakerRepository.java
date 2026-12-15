package com.teamplemate.meeting.repository;

import com.teamplemate.meeting.entity.MeetingSpeaker;
import org.springframework.data.jpa.repository.JpaRepository;

/** MeetingSpeaker 저장소. meeting 도메인 안에서만 쓴다. */
public interface MeetingSpeakerRepository extends JpaRepository<MeetingSpeaker, Long> {
}
