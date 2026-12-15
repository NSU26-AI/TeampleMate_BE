package com.teamplemate.meeting.repository;

import com.teamplemate.meeting.entity.MeetingParticipant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/** MeetingParticipant 저장소. meeting 도메인 안에서만 쓴다. */
public interface MeetingParticipantRepository extends JpaRepository<MeetingParticipant, Long> {

    /** 회의의 참석 예정자 전원. 응답 순서가 흔들리지 않게 id 순으로 돌려준다. */
    List<MeetingParticipant> findByMeetingIdOrderById(long meetingId);

    /** 한 회의의 한 팀원. 참석 예정자가 아니면 비어 있다. */
    Optional<MeetingParticipant> findByMeetingIdAndMemberId(long meetingId, long memberId);
}
