package com.teamplemate.meeting.repository;

import com.teamplemate.meeting.entity.MeetingCandidate;
import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface MeetingCandidateRepository extends JpaRepository<MeetingCandidate, Long> {
    List<MeetingCandidate> findByMeetingIdAndIdIn(long meetingId, Collection<Long> ids);
}
