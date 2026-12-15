/*
 * 회의록이 확정되었다는 도메인 이벤트(A051).
 *
 * 누가 발행하나: MinutesConfirmService(확정 트랜잭션 안에서).
 * 누가 받나: MemoryIndexService(확정된 결정의 RAG 색인). 구독은 반드시 AFTER_COMMIT으로 한다. 확정이 롤백되면
 *            색인하지 않고, 임베딩 서버 장애가 확정을 되돌리지 않게 하기 위해서다.
 * 값에는 ID만 담는다. 회의 내용은 구독자가 필요할 때 읽는다.
 */
package com.teamplemate.meeting.service;

public record MinutesConfirmedEvent(long meetingId, long roomId) {
}
