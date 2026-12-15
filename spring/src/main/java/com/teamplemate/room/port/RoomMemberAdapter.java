/*
 * RoomMemberPort의 구현. 활성 팀원 목록(room_members)에 그 팀원이 있는지로 답한다.
 *
 * 누가 부르나: meeting 도메인의 SpeakerService.
 * 무엇을 부르나: RoomLookupService(이미 있는 activeMemberIds). room 도메인 코드는 고치지 않았다.
 */
package com.teamplemate.room.port;

import com.teamplemate.meeting.port.RoomMemberPort;
import com.teamplemate.room.service.RoomLookupService;
import org.springframework.stereotype.Component;

@Component
public class RoomMemberAdapter implements RoomMemberPort {

    private final RoomLookupService rooms;

    public RoomMemberAdapter(RoomLookupService rooms) {
        this.rooms = rooms;
    }

    @Override
    public boolean isActiveMember(long roomId, long memberId) {
        return rooms.activeMemberIds(roomId).contains(memberId);
    }
}
