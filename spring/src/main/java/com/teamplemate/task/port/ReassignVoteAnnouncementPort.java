/*
 * 재배분 투표가 열렸음을 팀 대화에 알리는 포트. 메시지는 conversation 도메인 소유다.
 *
 * task가 conversation의 서비스를 직접 부르면 conversation → task 호출과 순환이 생기므로,
 * 인터페이스는 task에 두고 구현은 conversation/port의 어댑터가 맡는다.
 */
package com.teamplemate.task.port;

public interface ReassignVoteAnnouncementPort {

    /**
     * 투표 카드 메시지를 팀 대화에 남긴다. 호출자의 트랜잭션에 참여해야 한다.
     *
     * @param runId  투표를 연 에이전트 실행 ID
     * @param voteId 방금 연 투표 ID
     * @param body   팀에 보일 안내 문장
     */
    void announce(long roomId, long runId, long voteId, String body);
}
