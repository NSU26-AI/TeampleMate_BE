/* 투표의 유권자를 방에서 읽는 포트. 구현은 room/port의 RoomVoterAdapter다. */
package com.teamplemate.vote.port;

import java.util.List;

public interface VoterPort {

    /** @return 이 방의 활성 팀원 ID */
    List<Long> activeMemberIds(long roomId);
}
