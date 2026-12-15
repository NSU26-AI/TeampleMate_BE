/* openapi Meeting. 엔티티를 직렬화하지 않고 이 응답으로 바꿔 내보낸다. */
package com.teamplemate.meeting.dto;

import com.teamplemate.meeting.entity.Meeting;
import com.teamplemate.meeting.entity.MeetingAgendaItem;
import java.time.Instant;
import java.util.List;

public record MeetingResponse(String id, String roomId, String status, Instant startsAt, Instant endsAt,
        String location, int version, List<AgendaItemResponse> agendaItems) {

    public record AgendaItemResponse(String id, String text, String sourceKind) {
    }

    public static MeetingResponse of(Meeting meeting, List<MeetingAgendaItem> items) {
        return new MeetingResponse(String.valueOf(meeting.getId()), String.valueOf(meeting.getRoomId()),
                meeting.getStatus().name(), meeting.getStartsAt(), meeting.getEndsAt(), meeting.getLocation(),
                meeting.getVersion(), items.stream().map(i -> new AgendaItemResponse(String.valueOf(i.getId()),
                        i.getText(), i.getSourceKind().name())).toList());
    }
}
