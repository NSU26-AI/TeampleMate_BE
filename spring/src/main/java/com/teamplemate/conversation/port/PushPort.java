/*
 * 새 메시지를 알림으로 보내 달라고 요청하는 포트. 푸시 발송은 A 도메인 소유다
 * (분담안 2절 "메시지→알림": B가 메시지를 만들고 A가 알림을 보낸다).
 *
 * 누가 부르나: conversation 도메인의 메시지 생성 유스케이스.
 * 무엇을 부르나: 인터페이스만 있다. 실제 구현(Adapter)은 A의 푸시 서비스가 완성되면 연결한다.
 *
 * 언제 부르나: 메시지가 커밋된 뒤에 부른다(API 명세 6절 "V1 웹 푸시는 메시지 커밋 후 발송"). 롤백된 메시지를 알리지 않기 위해서다.
 *
 * 메시지 본문은 넘기지 않는다. 시그니처에 방과 멤버 ID만 둔다.
 */
package com.teamplemate.conversation.port;

/** 푸시 알림 요청. */
public interface PushPort {

    /** 방 전체에 알린다(팀 대화 메시지). */
    void notifyTeam(long roomId);

    /** 한 사람에게만 알린다(개인에게 보낸 메시지). */
    void notifyMember(long roomId, long memberId);
}
