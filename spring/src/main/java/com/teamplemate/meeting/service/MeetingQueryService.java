package com.teamplemate.meeting.service;

import com.teamplemate.meeting.dto.MeetingPage;
import com.teamplemate.meeting.dto.MeetingResponse;
import com.teamplemate.meeting.entity.MeetingAgendaItem;
import com.teamplemate.meeting.repository.MeetingAgendaItemRepository;
import com.teamplemate.meeting.repository.MeetingRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MeetingQueryService {
    private final MeetingRepository meetings;
    private final MeetingAgendaItemRepository agendas;

    public MeetingQueryService(MeetingRepository meetings, MeetingAgendaItemRepository agendas) {
        this.meetings = meetings;
        this.agendas = agendas;
    }

    @Transactional(readOnly = true)
    public MeetingResponse get(long roomId, long meetingId) {
        var meeting = meetings.findByIdAndRoomId(meetingId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        return MeetingResponse.of(meeting, agendas.findByMeetingIdOrderByPosition(meetingId));
    }

    @Transactional(readOnly = true)
    public MeetingPage list(long roomId, String rawCursor, String rawLimit) {
        int limit = pageSize(rawLimit);
        var cursor = MeetingCursor.decode(rawCursor, roomId);
        var pageRequest = PageRequest.of(0, limit + 1);
        var found = cursor == null ? meetings.firstPage(roomId, pageRequest)
                : meetings.before(roomId, cursor.createdAt(), cursor.id(), pageRequest);
        var page = found.subList(0, Math.min(limit, found.size()));
        Map<Long, List<MeetingAgendaItem>> items = page.isEmpty() ? Map.of()
                : agendas.findByMeetingIdInOrderByMeetingIdAscPositionAscIdAsc(page.stream().map(m -> m.getId()).toList())
                        .stream().collect(Collectors.groupingBy(MeetingAgendaItem::getMeetingId));
        var responses = page.stream().map(m -> MeetingResponse.of(m, items.getOrDefault(m.getId(), List.of()))).toList();
        String next = found.size() > limit
                ? new MeetingCursor(page.getLast().getCreatedAt(), page.getLast().getId()).encode(roomId) : null;
        return new MeetingPage(responses, next);
    }

    private static int pageSize(String raw) {
        if (raw == null) return 20;
        try {
            if (!raw.matches("[0-9]+")) throw new NumberFormatException();
            int size = Integer.parseInt(raw);
            if (size < 1 || size > 100) throw new NumberFormatException();
            return size;
        } catch (NumberFormatException ex) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
    }
}
