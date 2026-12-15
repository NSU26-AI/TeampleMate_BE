/* openapi Participant. 엔티티를 직렬화하지 않고, 판정한 attendanceStatus를 담아 내보낸다. */
package com.teamplemate.meeting.dto;

import com.teamplemate.meeting.entity.MeetingParticipant;
import java.time.Instant;

public record Participant(String memberId, boolean recordingConsented, Instant arrivedAt, String attendanceStatus) {

    public static Participant of(MeetingParticipant participant, String attendanceStatus) {
        return new Participant(String.valueOf(participant.getMemberId()),
                participant.getRecordingConsentAt() != null, participant.getArrivedAt(), attendanceStatus);
    }
}
