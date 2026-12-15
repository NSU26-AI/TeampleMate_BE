/*
 * 막힌 업무(팀원이 "막혔다"고 답한 업무)의 제목을 읽는 포트. 회의 확정(A042)이 안건 초안에 넣는다.
 *
 * 누가 부르나: meeting 도메인의 MeetingConfirmService.
 * 무엇을 부르나: 인터페이스만 있다. 구현은 conversation의 FollowupService.currentBlockedTasks(#114)를 부르는 어댑터다.
 */
package com.teamplemate.meeting.port;

import java.util.List;

public interface BlockedTaskPort {

    /**
     * @param roomId 방 ID
     * @return 이 방에서 지금 막힌 업무의 제목(팀에 공개된 답장 기준). 없으면 빈 목록
     */
    List<String> blockedTaskTitles(long roomId);
}
