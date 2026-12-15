/* openapi Utterance. 전사 발언 한 건. */
package com.teamplemate.meeting.dto;

import com.teamplemate.meeting.entity.Utterance;

public record UtteranceResponse(String id, String speakerId, int startMs, int endMs, String text, int sequence) {

    public static UtteranceResponse of(Utterance u) {
        return new UtteranceResponse(String.valueOf(u.getId()), String.valueOf(u.getSpeakerId()), u.getStartMs(),
                u.getEndMs(), u.getText(), u.getSequence());
    }
}
