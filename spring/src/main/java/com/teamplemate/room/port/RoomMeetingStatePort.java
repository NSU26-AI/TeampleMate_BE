/*
 * 방 상태(A090 get_room_status)에 필요한 회의·결정 정보를 room 도메인에 제공하는 포트.
 *
 * 누가 부르나: room의 AgentRoomStateService.
 * 구현: meeting/port/RoomMeetingStateAdapter. room 서비스가 meeting의 repository를 직접 쓰지 않게 하려고
 * (CLAUDE.md 5절) 이 인터페이스를 거친다.
 */
package com.teamplemate.room.port;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface RoomMeetingStatePort {

    /**
     * 보류 결정 한 건. 확정된 회의록의 DEFERRED 결정만 이 모양으로 나간다.
     *
     * @param conflictsWithId 충돌하는 이전 결정 ID. 없으면 null
     */
    record PendingDecision(long id, String text, String status, List<Long> sourceUtteranceIds,
            Long conflictsWithId) { }

    /** @return 방의 SCHEDULED 회의 중 방 현재 시각 이후에 시작하는 가장 빠른 회의 ID. 없으면 빈 값 */
    Optional<Long> nextMeetingId(long roomId);

    /** @return 방의 COMPLETED 회의 중 가장 최근 시작 시각. 없으면 빈 값 */
    Optional<Instant> lastMeetingAt(long roomId);

    /** @return 방의 보류(DEFERRED) 결정, id 오름차순. 확정되지 않은 초안과 다른 방의 결정은 없다 */
    List<PendingDecision> pendingDecisions(long roomId);
}
