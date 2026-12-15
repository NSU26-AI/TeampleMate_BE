/*
 * BlockedTaskPort의 실제 구현. conversation 도메인의 FollowupService.currentBlockedTasks를 불러
 * 막힌 업무의 제목만 안건에 쓰도록 넘긴다(답장 본문은 팀 안건에 넣지 않는다).
 */
package com.teamplemate.meeting.port;

import com.teamplemate.conversation.service.FollowupService;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class BlockedTaskAdapter implements BlockedTaskPort {

    private final FollowupService followups;

    public BlockedTaskAdapter(FollowupService followups) {
        this.followups = followups;
    }

    @Override
    public List<String> blockedTaskTitles(long roomId) {
        return followups.currentBlockedTasks(roomId).stream().map(FollowupService.BlockedTask::title).toList();
    }
}
