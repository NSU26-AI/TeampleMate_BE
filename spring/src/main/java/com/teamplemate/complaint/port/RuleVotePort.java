/*
 * 팀 규칙 투표를 여는 포트. 투표 엔진은 A 도메인 소유다(분담안 2절 "도메인→투표 생성", ERD kind=TEAM_RULE).
 *
 * 누가 부르나: complaint 도메인의 규칙 게시 서비스. 검토 통과, 제보자 승인, 문구의 이름 금지 검사를
 *              모두 마친 뒤에만 부른다(CLAUDE.md 7절).
 * 무엇을 부르나: 인터페이스만 있다. 실제 구현(Adapter)은 A의 투표 서비스가 완성되면 연결한다.
 *
 * A 연동 때 확인할 것: 구현은 호출자의 트랜잭션에 참여해야 한다고 기대한다(게시가 롤백되면 투표도 남지 않아야 한다).
 *
 * 선택지가 2~3개인지의 검사는 게시 서비스의 몫이라 이 포트에서는 하지 않는다.
 */
package com.teamplemate.complaint.port;

import com.teamplemate.shared.port.OpenedVote;
import java.time.Instant;
import java.util.List;

/** 규칙 투표 생성. 고충 연결 정보는 넘기지 않는다(투표는 팀 전체에게 보인다). */
public interface RuleVotePort {

    /**
     * @param roomId         방 ID
     * @param ruleProposalId 결과를 돌려받아 적용할 규칙 제안 ID
     * @param title          투표 제목
     * @param optionLabels   선택지 문구(2~3개, 호출자가 검사)
     * @param closesAt       투표 마감 시각
     * @return 만들어진 투표(A104 응답 Vote 를 채울 값)
     */
    OpenedVote open(long roomId, long ruleProposalId, String title, List<String> optionLabels, Instant closesAt);
}
