/*
 * 임시 어댑터: 항상 빈 목록을 돌려준다. #114(FollowupService.currentBlockedTasks)가 병합되면 그 서비스를 부르는
 * 어댑터로 바꾸고 이 클래스는 삭제한다. 막힌 업무가 없다고 보고 안건에 넣지 않을 뿐 확정은 막지 않는다.
 */
package com.teamplemate.meeting.port;

import java.util.List;

public class NoBlockedTaskAdapter implements BlockedTaskPort {

    @Override
    public List<String> blockedTaskTitles(long roomId) {
        return List.of();
    }
}
