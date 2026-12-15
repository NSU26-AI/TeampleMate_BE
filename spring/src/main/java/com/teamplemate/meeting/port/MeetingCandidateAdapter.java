/*
 * MeetingCandidatePort의 실제 구현. 후보 계산(A040)이 저장한 meeting_candidates를 읽는다.
 *
 * 누가 부르나: MeetingTimeVoteService(A041).
 * 무엇을 부르나: meeting 저장소 둘(같은 meeting 도메인이라 직접 쓴다).
 */
package com.teamplemate.meeting.port;

import com.teamplemate.meeting.repository.MeetingCandidateRepository;
import com.teamplemate.meeting.repository.MeetingRepository;
import java.util.List;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class MeetingCandidateAdapter implements MeetingCandidatePort {

    private final MeetingRepository meetings;
    private final MeetingCandidateRepository candidates;

    public MeetingCandidateAdapter(MeetingRepository meetings, MeetingCandidateRepository candidates) {
        this.meetings = meetings;
        this.candidates = candidates;
    }

    /** 회의가 이 방의 것이 아니면 빈 목록이다. 후보는 회의 ID로 한 번 더 걸러져 다른 회의의 후보도 빠진다. */
    @Override
    @Transactional(readOnly = true)
    public List<Candidate> find(long roomId, long meetingId, List<Long> candidateIds) {
        if (meetings.findByIdAndRoomId(meetingId, roomId).isEmpty()) {
            return List.of();
        }
        return candidates.findByMeetingIdAndIdIn(meetingId, candidateIds).stream()
                .map(c -> new Candidate(c.getId(), c.getStartsAt(), c.getEndsAt(), c.getRelaxation().name(),
                        c.getLateMemberId(), c.getExpiresAt()))
                .toList();
    }
}
