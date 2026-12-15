/*
 * 회의 최소 생성. 일정이 정해진 회의(SCHEDULED)와 참석 예정자를 한 번에 만든다.
 *
 * 누가 부르나: 회의 후속 기능(회의록 정리, 동의·출석)의 테스트와 시연 시드. HTTP로는 열지 않는다.
 * 후보 조율·투표로 일정을 정하는 정식 생성(A037~A042)은 팀원 범위다.
 */
package com.teamplemate.meeting.service;

import com.teamplemate.meeting.entity.Meeting;
import com.teamplemate.meeting.entity.MeetingParticipant;
import com.teamplemate.meeting.repository.MeetingParticipantRepository;
import com.teamplemate.meeting.repository.MeetingRepository;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MeetingCreationService {

    private final MeetingRepository meetings;
    private final MeetingParticipantRepository participants;

    public MeetingCreationService(MeetingRepository meetings, MeetingParticipantRepository participants) {
        this.meetings = meetings;
        this.participants = participants;
    }

    /**
     * @param participantMemberIds 참석 예정자(방 구성원 ID). 이 방의 구성원인지는 호출자가 보장한다(FK는 room_members(id)만 보므로 다른 방 팀원은 막지 못한다). 중복은 DB 유일 제약이 거절한다
     * @return 새 회의 ID
     */
    @Transactional
    public long createScheduled(long roomId, Instant startsAt, Instant endsAt, List<Long> participantMemberIds) {
        long meetingId = meetings.save(Meeting.scheduled(roomId, startsAt, endsAt)).getId();
        for (long memberId : participantMemberIds) {
            participants.save(MeetingParticipant.of(meetingId, memberId));
        }
        return meetingId;
    }
}
