/*
 * 방의 활성 팀원인지 묻는 포트. 방 구성원은 A 도메인 소유다.
 *
 * 누가 부르나: meeting 도메인의 SpeakerService(화자를 팀원에게 연결하기 전 확인, A053).
 * 무엇을 부르나: 인터페이스만 있다. 구현은 room/port의 RoomMemberAdapter다.
 */
package com.teamplemate.meeting.port;

public interface RoomMemberPort {

    /**
     * @param roomId   방 ID
     * @param memberId room_members.id
     * @return 이 방의 활성(ACTIVE) 팀원이면 true. 다른 방 팀원, 나간 팀원, 없는 ID는 false
     */
    boolean isActiveMember(long roomId, long memberId);
}
