package com.teamplemate.meeting.repository;

import com.teamplemate.meeting.entity.MeetingMinutes;
import org.springframework.data.jpa.repository.JpaRepository;

/** MeetingMinutes 저장소. meeting 도메인 안에서만 쓴다. */
public interface MeetingMinutesRepository extends JpaRepository<MeetingMinutes, Long> {
}
