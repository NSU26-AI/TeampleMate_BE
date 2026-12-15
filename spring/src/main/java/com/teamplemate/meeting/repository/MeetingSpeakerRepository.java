package com.teamplemate.meeting.repository;

import com.teamplemate.meeting.entity.MeetingSpeaker;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/** MeetingSpeaker 저장소. meeting 도메인 안에서만 쓴다. */
public interface MeetingSpeakerRepository extends JpaRepository<MeetingSpeaker, Long> {

    List<MeetingSpeaker> findByMeetingIdOrderById(long meetingId);

    /** 화자는 반드시 회의와 함께 찾는다. 다른 회의의 화자 id를 넣어도 찾지 못한다. */
    Optional<MeetingSpeaker> findByIdAndMeetingId(long id, long meetingId);
}
