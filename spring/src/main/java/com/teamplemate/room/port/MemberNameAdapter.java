/*
 * MemberNamePort의 구현. 이름 검사에 쓸 팀원 닉네임 목록을 room_members 값으로 답한다.
 *
 * 누가 부르나: complaint 도메인의 service(고충 요약, 규칙 초안·검토·투표 문구의 이름 검사).
 * 무엇을 부르나: RoomLookupService.
 */
package com.teamplemate.room.port;

import com.teamplemate.complaint.port.MemberNamePort;
import com.teamplemate.room.service.RoomLookupService;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class MemberNameAdapter implements MemberNamePort {

    private final RoomLookupService rooms;

    public MemberNameAdapter(RoomLookupService rooms) {
        this.rooms = rooms;
    }

    @Override
    public List<String> findAllNames(long roomId) {
        return rooms.nicknames(roomId);
    }
}
