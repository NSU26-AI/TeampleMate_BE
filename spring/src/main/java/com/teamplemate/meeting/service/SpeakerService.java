/*
 * 화자 이름 매핑(A053). 화자 분리가 만든 화자를 같은 방 팀원에게 연결하거나 연결을 푼다.
 *
 * 누가 부르나: SpeakerController(방 구성원 확인은 호출자).
 * 무엇을 쓰나: meeting 도메인의 저장소, RoomMemberPort(방의 활성 팀원인지, room 도메인 소유).
 *
 * 정한 것: 확정된 회의록의 화자도 바꿀 수 있고, 한 팀원을 여러 화자에 연결할 수 있다
 * (같은 사람이 화자 분리에서 둘로 나뉠 수 있다).
 */
package com.teamplemate.meeting.service;

import com.teamplemate.meeting.dto.SpeakerResponse;
import com.teamplemate.meeting.entity.MeetingSpeaker;
import com.teamplemate.meeting.entity.SpeakerMappingSource;
import com.teamplemate.meeting.port.RoomMemberPort;
import com.teamplemate.meeting.repository.MeetingRepository;
import com.teamplemate.meeting.repository.MeetingSpeakerRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SpeakerService {

    private final MeetingRepository meetings;
    private final MeetingSpeakerRepository speakers;
    private final RoomMemberPort roomMembers;

    public SpeakerService(MeetingRepository meetings, MeetingSpeakerRepository speakers,
            RoomMemberPort roomMembers) {
        this.meetings = meetings;
        this.speakers = speakers;
        this.roomMembers = roomMembers;
    }

    /**
     * @param memberId 연결할 팀원(room_members.id). null이면 연결을 푼다(UNMAPPED)
     * @throws ApiException RESOURCE_NOT_FOUND(이 방의 회의가 아니거나 이 회의의 화자가 아님),
     *                      VALIDATION_ERROR(이 방의 활성 팀원이 아님)
     */
    @Transactional
    public SpeakerResponse map(long roomId, long meetingId, long speakerId, Long memberId) {
        meetings.findByIdAndRoomId(meetingId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        MeetingSpeaker speaker = speakers.findByIdAndMeetingId(speakerId, meetingId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (memberId == null) {
            speaker.unmap();
        } else {
            // "같은 방 닉네임 후보만"(A053). 다른 방 팀원이나 나간 팀원은 후보가 아니다
            if (!roomMembers.isActiveMember(roomId, memberId)) {
                throw new ApiException(ErrorCode.VALIDATION_ERROR, "이 방의 팀원이 아닙니다.");
            }
            speaker.mapTo(memberId, SpeakerMappingSource.MANUAL);
        }
        return SpeakerResponse.of(speaker);
    }
}
