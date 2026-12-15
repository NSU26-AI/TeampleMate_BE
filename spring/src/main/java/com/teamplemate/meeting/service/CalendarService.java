/*
 * 캘린더 파일 만들기(A043). 확정된 회의만 .ics로 내려준다.
 *
 * 누가 부르나: MeetingController.
 * 무엇을 부르나: meeting 저장소, IcsCalendar(순수 작성기).
 */
package com.teamplemate.meeting.service;

import com.teamplemate.meeting.entity.Meeting;
import com.teamplemate.meeting.entity.MeetingAgendaItem;
import com.teamplemate.meeting.entity.MeetingStatus;
import com.teamplemate.meeting.repository.MeetingAgendaItemRepository;
import com.teamplemate.meeting.repository.MeetingRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CalendarService {

    // 일정이 확정된 뒤의 상태. DRAFT·VOTING은 시각이 정해지지 않았고 CANCELLED는 열리지 않는 회의다
    private static final Set<MeetingStatus> CONFIRMED = EnumSet.of(MeetingStatus.SCHEDULED,
            MeetingStatus.PROCESSING, MeetingStatus.COMPLETED);

    private final MeetingRepository meetings;
    private final MeetingAgendaItemRepository items;

    public CalendarService(MeetingRepository meetings, MeetingAgendaItemRepository items) {
        this.meetings = meetings;
        this.items = items;
    }

    /**
     * @return .ics 파일 내용
     * @throws ApiException RESOURCE_NOT_FOUND(이 방의 회의가 아님), INVALID_STATE(확정 전이거나 취소된 회의)
     */
    @Transactional(readOnly = true)
    public String render(long roomId, long meetingId) {
        Meeting meeting = meetings.findByIdAndRoomId(meetingId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!CONFIRMED.contains(meeting.getStatus()) || meeting.getStartsAt() == null) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        List<String> agenda = items.findByMeetingIdOrderByPosition(meetingId).stream()
                .map(MeetingAgendaItem::getText).toList();
        return IcsCalendar.render("meeting-" + meetingId + "@teamplemate", "팀플 회의", meeting.getUpdatedAt(),
                meeting.getStartsAt(), meeting.getEndsAt(), meeting.getVersion(), meeting.getLocation(), agenda);
    }
}
