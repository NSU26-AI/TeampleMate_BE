/*
 * 에이전트용 방 상태 조회(A090 get_room_status).
 *
 * 누가 부르나: RoomStatusToolController. 무엇을 부르나: RoomRepository(room 소유),
 * RoomTaskProgressPort(진행률), RoomMeetingStatePort(회의·보류 결정, meeting 쪽 어댑터가 구현).
 * 읽기만 하며 모든 값은 Spring이 계산한다(LLM이 낸 숫자는 쓰지 않는다).
 */
package com.teamplemate.room.service;

import com.teamplemate.room.dto.AgentRoomState;
import com.teamplemate.room.dto.DecisionResponse;
import com.teamplemate.room.dto.RoomResponse;
import com.teamplemate.room.port.RoomMeetingStatePort;
import com.teamplemate.room.port.RoomTaskProgressPort;
import com.teamplemate.room.repository.RoomRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AgentRoomStateService {

    private final RoomRepository rooms;
    private final RoomTaskProgressPort taskProgress;
    private final RoomMeetingStatePort meetingState;

    public AgentRoomStateService(RoomRepository rooms, RoomTaskProgressPort taskProgress,
            RoomMeetingStatePort meetingState) {
        this.rooms = rooms;
        this.taskProgress = taskProgress;
        this.meetingState = meetingState;
    }

    /**
     * @param roomId 방 ID
     * @return 방 정보, 보류 결정, 마지막 회의 시각. 과제·마일스톤은 아직 비어 있다
     * @throws ApiException 방이 없으면 RESOURCE_NOT_FOUND
     */
    @Transactional(readOnly = true)
    public AgentRoomState get(long roomId) {
        var room = rooms.findById(roomId).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        int progress = taskProgress.progressByRoom(List.of(roomId)).getOrDefault(roomId, 0);
        Long nextMeetingId = meetingState.nextMeetingId(roomId).orElse(null);
        List<DecisionResponse> pending = meetingState.pendingDecisions(roomId).stream()
                .map(d -> new DecisionResponse(String.valueOf(d.id()), d.text(), d.status(),
                        d.sourceUtteranceIds().stream().map(String::valueOf).toList(),
                        d.conflictsWithId() == null ? null : d.conflictsWithId().toString()))
                .toList();
        // assignment와 milestones: 과제·계획 테이블이 아직 없다. A 담당이 과제·계획 구현 때 채운다.
        return new AgentRoomState(RoomResponse.overview(room, progress, nextMeetingId), null, List.of(), pending,
                meetingState.lastMeetingAt(roomId).orElse(null));
    }
}
