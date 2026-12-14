/*
 * MemberDisplayNamePort의 구현. 팀원을 부를 이름으로 그 방의 닉네임(room_members)을 답한다.
 *
 * 누가 부르나: 답장 BLOCKED의 도움 요청 메시지(BlockedReplyEffect, A100).
 * 무엇을 부르나: RoomLookupService.
 */
package com.teamplemate.room.port;

import com.teamplemate.conversation.port.MemberDisplayNamePort;
import com.teamplemate.room.service.RoomLookupService;
import java.util.Optional;
import org.springframework.stereotype.Component;

@Component
public class MemberDisplayNameAdapter implements MemberDisplayNamePort {

    private final RoomLookupService rooms;

    public MemberDisplayNameAdapter(RoomLookupService rooms) {
        this.rooms = rooms;
    }

    @Override
    public Optional<String> find(long roomId, long memberId) {
        return rooms.nickname(roomId, memberId);
    }
}
