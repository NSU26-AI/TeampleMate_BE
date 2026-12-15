package com.teamplemate.meeting.repository;

import com.teamplemate.meeting.entity.Meeting;
import org.springframework.data.jpa.repository.JpaRepository;

/** Meeting 저장소. meeting 도메인 안에서만 쓴다. */
public interface MeetingRepository extends JpaRepository<Meeting, Long> {
}
