/*
 * 팀원의 표시 이름을 묻는 포트. 사용자와 방 구성원은 A 도메인 소유다.
 *
 * 누가 부르나: 답장 BLOCKED의 도움 요청 메시지(BlockedReplyEffect, A100).
 * 무엇을 부르나: 인터페이스만 있다. 구현은 room/port의 MemberDisplayNameAdapter다.
 */
package com.teamplemate.conversation.port;

import java.util.Optional;

/** 표시 이름 조회. */
public interface MemberDisplayNamePort {

    /** 이 방에서 이 팀원을 부르는 닉네임(memberId는 room_members.id). 나간 멤버도 돌려주고, 이 방의 멤버가 아니면 비어 있다. */
    Optional<String> find(long roomId, long memberId);
}
