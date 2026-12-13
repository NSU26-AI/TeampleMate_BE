/*
 * "지금 요청한 사람이 이 방의 누구인가"를 묻는 포트. 인증, 사용자, 방 구성원은 A 도메인 소유다.
 *
 * 누가 부르나: B 도메인의 외부 API(/api/v1) controller와 service.
 * 무엇을 부르나: 인터페이스만 있다. A의 인증이 오기 전에는 UnavailableCurrentMemberAdapter가 모두 거절한다.
 */
package com.teamplemate.shared.port;

/** 현재 요청자의 방 구성원 정보 조회. */
public interface CurrentMemberPort {

    /**
     * 현재 요청자가 이 방의 구성원인지 확인하고 돌려준다. 호출하는 쪽은 반환값이 있으면 구성원이라고 믿어도 된다.
     * 모든 구현(임시 어댑터, 실제 어댑터, Fake)은 아래 예외 의미를 똑같이 지킨다.
     *
     * @param roomId URL의 방 ID
     * @return 이 방에서의 요청자 정보
     * @throws com.teamplemate.shared.error.ApiException UNAUTHENTICATED(401): 요청자를 인증하지 못했을 때.
     *         FORBIDDEN(403): 인증은 됐지만 이 방의 구성원이 아닐 때
     */
    CurrentMember require(long roomId);

    /**
     * @param memberId 이 방에서의 팀원 ID(사용자 ID가 아니라 방 구성원 ID)
     * @param owner    방장이면 true
     */
    record CurrentMember(long memberId, boolean owner) {
    }
}
