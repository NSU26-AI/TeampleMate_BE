/*
 * 에이전트가 읽는 방 상태(openapi AgentRoomState). A090 get_room_status의 응답이다.
 *
 * 부분 구현: 과제(assignment)와 마일스톤(milestones) 테이블은 과제·계획 기능(A 담당)이 만든다.
 * 아직 없어서 assignment는 항상 null, milestones는 항상 빈 목록이다. A 담당이 과제·계획 구현 때 채운다.
 *
 * @param assignment 과제 정보. 지금은 항상 null(Object 타입으로 둔 이유: 모양이 정해지면 그때 타입을 만든다)
 * @param lastMeetingAt 마지막 완료 회의 시각. 없으면 null
 */
package com.teamplemate.room.dto;

import java.time.Instant;
import java.util.List;

public record AgentRoomState(RoomResponse room, Object assignment, List<Object> milestones,
        List<DecisionResponse> pendingDecisions, Instant lastMeetingAt) {
}
