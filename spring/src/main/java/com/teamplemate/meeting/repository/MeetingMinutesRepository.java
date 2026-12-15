package com.teamplemate.meeting.repository;

import com.teamplemate.meeting.entity.MeetingMinutes;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/** MeetingMinutes 저장소. meeting 도메인 안에서만 쓴다. */
public interface MeetingMinutesRepository extends JpaRepository<MeetingMinutes, Long> {

    /** 이 회의에 회의록이 이미 있는지. 재처리가 기존 회의록을 덮어쓰지 못하게 막는 데 쓴다. */
    boolean existsByMeetingId(long meetingId);

    /** 회의의 회의록(회의마다 하나). */
    Optional<MeetingMinutes> findByMeetingId(long meetingId);
}
