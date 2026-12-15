/*
 * 채택된 시간으로 회의 확정(A042). 방장이 장소와 안건을 보완해 회의를 SCHEDULED로 만든다.
 *
 * 누가 부르나: MeetingController.
 * 무엇을 부르나: meeting 저장소, BlockedTaskPort(막힌 업무), RoomClockPort, IdempotencyService.
 *
 * 안건은 요청의 안건(MANUAL) 뒤에 지난 회의에서 미룬 결정(DEFERRED_DECISION)과 막힌 업무(BLOCKED_TASK)를 붙인다.
 * 가까운 마일스톤은 과제·계획(P1) 테이블이 아직 없어 넣지 않는다. 이미 A044로 만든 안건이 있으면 그대로 두고 뒤에 이어 붙인다.
 */
package com.teamplemate.meeting.service;

import com.teamplemate.meeting.dto.MeetingConfirm;
import com.teamplemate.meeting.dto.MeetingResponse;
import com.teamplemate.meeting.entity.AgendaSourceKind;
import com.teamplemate.meeting.entity.Decision;
import com.teamplemate.meeting.entity.DecisionStatus;
import com.teamplemate.meeting.entity.Meeting;
import com.teamplemate.meeting.entity.MeetingAgendaItem;
import com.teamplemate.meeting.port.BlockedTaskPort;
import com.teamplemate.meeting.repository.DecisionRepository;
import com.teamplemate.meeting.repository.MeetingAgendaItemRepository;
import com.teamplemate.meeting.repository.MeetingRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.idempotency.IdempotentResponse;
import com.teamplemate.shared.port.CurrentMemberPort.CurrentMember;
import com.teamplemate.room.entity.Room;
import com.teamplemate.room.port.RoomPhasePort;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class MeetingConfirmService {

    private final MeetingRepository meetings;
    private final MeetingAgendaItemRepository items;
    private final DecisionRepository decisions;
    private final BlockedTaskPort blockedTasks;
    private final IdempotencyService idempotency;
    private final RoomPhasePort roomPhases;

    public MeetingConfirmService(MeetingRepository meetings, MeetingAgendaItemRepository items,
            DecisionRepository decisions, BlockedTaskPort blockedTasks, IdempotencyService idempotency,
            RoomPhasePort roomPhases) {
        this.meetings = meetings;
        this.items = items;
        this.decisions = decisions;
        this.blockedTasks = blockedTasks;
        this.idempotency = idempotency;
        this.roomPhases = roomPhases;
    }

    /**
     * @return 확정된 회의(version이 1 올라간다)
     * @throws ApiException FORBIDDEN(방장 아님), RESOURCE_NOT_FOUND(이 방의 회의가 아님), VERSION_CONFLICT,
     *                      INVALID_STATE(투표 중이 아니거나 채택된 시간이 없음), IDEMPOTENCY_KEY_REUSED
     */
    public MeetingResponse confirm(long roomId, long meetingId, CurrentMember actor, String key,
            MeetingConfirm request) {
        if (!actor.owner()) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        if (meetings.findByIdAndRoomId(meetingId, roomId).isEmpty()) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        return idempotency.execute(
                idempotency.scope("member:" + actor.memberId(), "PUT",
                        "/api/v1/rooms/" + roomId + "/meetings/" + meetingId + "/confirmation"),
                key, request, MeetingResponse.class,
                () -> new IdempotentResponse<>(200, confirmLocked(roomId, meetingId, request))).body();
    }

    // 멱등 트랜잭션 안에서 부른다. 회의 행 잠금으로 동시에 온 확정 중 하나만 성공한다
    private MeetingResponse confirmLocked(long roomId, long meetingId, MeetingConfirm request) {
        Meeting meeting = meetings.findForUpdate(meetingId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (meeting.getVersion() != request.version()) {
            throw new ApiException(ErrorCode.VERSION_CONFLICT);
        }
        meeting.confirm(blankToNull(request.location()));
        roomPhases.advanceTo(roomId, Room.Phase.MEETING_SCHEDULED);
        meetings.flush();

        int position = items.findByMeetingIdOrderByPosition(meetingId).size();
        List<MeetingAgendaItem> added = new ArrayList<>();
        if (request.agendaItems() != null) {
            for (String text : request.agendaItems()) {
                added.add(MeetingAgendaItem.of(meetingId, text, AgendaSourceKind.MANUAL, null, position++));
            }
        }
        for (Decision deferred : decisions.findConfirmedByRoomAndStatus(roomId, DecisionStatus.DEFERRED)) {
            added.add(MeetingAgendaItem.of(meetingId, deferred.getText(), AgendaSourceKind.DEFERRED_DECISION,
                    deferred.getId(), position++));
        }
        for (String title : blockedTasks.blockedTaskTitles(roomId)) {
            added.add(MeetingAgendaItem.of(meetingId, "막힌 업무: " + title, AgendaSourceKind.BLOCKED_TASK, null,
                    position++));
        }
        items.saveAll(added);
        return MeetingResponse.of(meeting, items.findByMeetingIdOrderByPosition(meetingId));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
