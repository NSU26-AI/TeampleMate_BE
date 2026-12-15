/*
 * 안건 수정(A044). 방장이 보낸 목록으로 안건을 통째로 바꾼다.
 *
 * 누가 부르나: MeetingController.
 * 무엇을 쓰나: meeting 도메인의 저장소만 쓴다. 방장 여부는 호출자가 CurrentMember로 넘긴다.
 */
package com.teamplemate.meeting.service;

import com.teamplemate.meeting.dto.AgendaPatch;
import com.teamplemate.meeting.dto.MeetingResponse;
import com.teamplemate.meeting.entity.AgendaSourceKind;
import com.teamplemate.meeting.entity.Meeting;
import com.teamplemate.meeting.entity.MeetingAgendaItem;
import com.teamplemate.meeting.repository.MeetingAgendaItemRepository;
import com.teamplemate.meeting.repository.MeetingRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.CurrentMemberPort.CurrentMember;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AgendaService {

    private final MeetingRepository meetings;
    private final MeetingAgendaItemRepository items;

    public AgendaService(MeetingRepository meetings, MeetingAgendaItemRepository items) {
        this.meetings = meetings;
        this.items = items;
    }

    /**
     * @return 바뀐 뒤의 회의(version이 1 올라간다)
     * @throws ApiException FORBIDDEN(방장 아님), RESOURCE_NOT_FOUND(이 방의 회의가 아님),
     *                      VERSION_CONFLICT(version이 다름)
     */
    @Transactional
    public MeetingResponse replace(long roomId, long meetingId, CurrentMember actor, AgendaPatch patch) {
        if (!actor.owner()) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        Meeting meeting = meetings.findByIdAndRoomId(meetingId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (meeting.getVersion() != patch.version()) {
            throw new ApiException(ErrorCode.VERSION_CONFLICT);
        }
        // 항목은 전체 교체한다. 요청의 id는 쓰지 않고, 손으로 넣은 안건이므로 MANUAL로 저장한다
        items.deleteAllByMeetingId(meetingId);
        List<AgendaPatch.Item> requested = patch.items();
        items.saveAll(IntStream.range(0, requested.size()).mapToObj(i -> MeetingAgendaItem.of(meetingId,
                requested.get(i).text(), AgendaSourceKind.MANUAL, null, i)).toList());
        // 안건은 다른 테이블이라 회의 행을 갱신 표시해야 version이 오른다. flush로 새 version을 응답에 담는다.
        // (벌크 삭제가 영속성 컨텍스트를 비우므로, 삭제 뒤에 다시 읽은 회의를 갱신한다)
        Meeting current = meetings.findByIdAndRoomId(meetingId, roomId).orElseThrow();
        current.touch(Instant.now());
        meetings.flush();
        return MeetingResponse.of(current, items.findByMeetingIdOrderByPosition(meetingId));
    }
}
