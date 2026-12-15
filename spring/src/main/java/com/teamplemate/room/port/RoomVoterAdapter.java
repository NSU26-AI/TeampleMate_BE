/*
 * VoterPort의 구현. 투표 유권자 스냅샷에 쓸 활성 팀원을 room_members 값으로 답한다.
 *
 * 누가 부르나: vote 도메인의 VoteService.
 * 무엇을 부르나: RoomLookupService.
 */
package com.teamplemate.room.port;

import com.teamplemate.room.service.RoomLookupService;
import com.teamplemate.vote.port.VoterPort;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class RoomVoterAdapter implements VoterPort {

    private final RoomLookupService rooms;

    public RoomVoterAdapter(RoomLookupService rooms) {
        this.rooms = rooms;
    }

    @Override
    public List<Long> activeMemberIds(long roomId) {
        return rooms.activeMemberIds(roomId);
    }
}
