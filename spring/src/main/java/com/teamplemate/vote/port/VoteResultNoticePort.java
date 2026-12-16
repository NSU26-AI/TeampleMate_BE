/*
 * 재배분 투표의 결과를 팀 대화에 알리는 포트(이슈 #149). 팀 대화는 conversation 도메인 소유다.
 *
 * 누가 부르나: VoteApplier(결과 적용 직후, 적용 불가로 취소한 직후).
 * 무엇을 부르나: 구현은 conversation/port의 VoteResultNoticeAdapter다(vote가 conversation을 직접 알지 않게 하는 방향 역전,
 * task의 ReassignVoteAnnouncementPort와 같은 방식).
 */
package com.teamplemate.vote.port;

/** 투표 결과 알림. 부르는 쪽의 트랜잭션에 참여하므로 그 트랜잭션이 되돌려지면 알림도 남지 않는다. */
public interface VoteResultNoticePort {

    /** 재배분 결과가 적용됐다고 팀 대화에 남긴다. @param label 당선 선택지의 문구 */
    void reassignApplied(long roomId, String label);

    /** 재배분 결과를 적용하지 못해 취소했다고 팀 대화에 남긴다. 사유 코드·내부 정보는 넣지 않는다. */
    void reassignCancelled(long roomId);
}
