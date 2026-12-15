/*
 * RoomMeetingStatePort의 실제 구현. 회의와 결정은 meeting 도메인 소유라서 어댑터도 meeting에 둔다.
 *
 * 누가 부르나: room의 AgentRoomStateService(A090 get_room_status).
 * 무엇을 부르나: MeetingRepository, DecisionRepository(둘 다 meeting 소유), RoomClockPort(방 기준 현재 시각).
 * 현재 시각을 서버 시계가 아니라 RoomClockPort.roomNow로 읽는 이유: 시연에서 시간을 옮겨도(F-17) "다음 회의"가 맞아야 한다.
 * 방 시각은 nextMeetingId 호출 한 번에 한 번만 읽는다.
 */
package com.teamplemate.meeting.port;

import com.teamplemate.meeting.entity.Decision;
import com.teamplemate.meeting.entity.DecisionStatus;
import com.teamplemate.meeting.entity.Meeting;
import com.teamplemate.meeting.entity.MeetingStatus;
import com.teamplemate.meeting.repository.DecisionRepository;
import com.teamplemate.meeting.repository.MeetingRepository;
import com.teamplemate.room.port.RoomMeetingStatePort;
import com.teamplemate.shared.port.RoomClockPort;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class RoomMeetingStateAdapter implements RoomMeetingStatePort {

    private final MeetingRepository meetings;
    private final DecisionRepository decisions;
    private final RoomClockPort clock;

    public RoomMeetingStateAdapter(MeetingRepository meetings, DecisionRepository decisions, RoomClockPort clock) {
        this.meetings = meetings;
        this.decisions = decisions;
        this.clock = clock;
    }

    /** 이미 시작 시각이 지난 SCHEDULED 회의와 취소된 회의는 "다음 회의"가 아니므로 뺀다. */
    @Override
    @Transactional(readOnly = true)
    public Optional<Long> nextMeetingId(long roomId) {
        return meetings.findFirstByRoomIdAndStatusAndStartsAtAfterOrderByStartsAtAsc(roomId,
                MeetingStatus.SCHEDULED, clock.roomNow(roomId)).map(Meeting::getId);
    }

    /** 완료된 회의만 센다. 취소·예정 회의는 "마지막으로 모인 때"가 아니다. */
    @Override
    @Transactional(readOnly = true)
    public Optional<Instant> lastMeetingAt(long roomId) {
        return meetings.findFirstByRoomIdAndStatusOrderByStartsAtDesc(roomId, MeetingStatus.COMPLETED)
                .map(Meeting::getStartsAt);
    }

    /** 확정된 회의록의 보류 결정만. 초안은 사람이 검토하기 전이라 에이전트가 근거로 삼으면 안 된다. */
    @Override
    @Transactional(readOnly = true)
    public List<PendingDecision> pendingDecisions(long roomId) {
        return decisions.findConfirmedByRoomAndStatus(roomId, DecisionStatus.DEFERRED).stream()
                .map(RoomMeetingStateAdapter::toPending)
                .toList();
    }

    private static PendingDecision toPending(Decision d) {
        return new PendingDecision(d.getId(), d.getText(), d.getStatus().name(), d.getSourceUtteranceIds(),
                d.getConflictsWithId());
    }
}
