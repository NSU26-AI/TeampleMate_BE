/*
 * 방 멤버의 이름 목록을 묻는 포트. 사용자와 방 멤버는 A 도메인 소유다.
 *
 * 누가 부르나: complaint 도메인의 service. 규칙 투표 문구에 팀원 이름이나 닉네임이 있는지
 *              RuleProposalPolicy 로 검사하기 전에 부른다(CLAUDE.md 7절).
 * 무엇을 부르나: 인터페이스만 있다. 실제 구현(Adapter)은 A의 방 서비스가 완성되면 연결한다.
 */
package com.teamplemate.complaint.port;

import java.util.List;

/** 방 멤버 이름 조회. */
public interface MemberNamePort {

    /**
     * @param roomId 방 ID
     * @return 이름과 닉네임 전부. 나간(LEFT) 멤버도 포함한다. 문구에 옛 팀원 이름이 들어가도 안 되기 때문이다
     */
    List<String> findAllNames(long roomId);
}
