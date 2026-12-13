/*
 * "팀 메시지를 저장했다"는 내부 이벤트. MessageService가 내고 MessagePushListener가 커밋 후에 받는다.
 */
package com.teamplemate.conversation.service;

/**
 * @param notifyMemberId 한 사람에게만 알릴 때의 대상. 방 전체에 알리면 null
 */
record MessagePosted(long roomId, Long notifyMemberId) {
}
