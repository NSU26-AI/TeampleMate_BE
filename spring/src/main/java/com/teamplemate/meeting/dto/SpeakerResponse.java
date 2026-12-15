/* openapi Speaker. 엔티티를 직렬화하지 않고 필요한 값만 문자열 ID로 내보낸다. */
package com.teamplemate.meeting.dto;

import com.teamplemate.meeting.entity.MeetingSpeaker;

public record SpeakerResponse(String id, String speakerKey, String memberId, String mappingSource) {

    public static SpeakerResponse of(MeetingSpeaker speaker) {
        return new SpeakerResponse(String.valueOf(speaker.getId()), speaker.getSpeakerKey(),
                speaker.getMemberId() == null ? null : String.valueOf(speaker.getMemberId()),
                speaker.getMappingSource().name());
    }
}
