/*
 * 회의록이 확정되었다는 도메인 이벤트(A051).
 *
 * 누가 발행하나: MinutesConfirmService(확정 트랜잭션 안에서).
 * 누가 받나: 아직 없다. 확정된 회의록의 RAG 색인(Task 9)이 구독자를 추가한다.
 * 값에는 ID만 담는다. 회의 내용은 구독자가 필요할 때 읽는다.
 */
package com.teamplemate.meeting.service;

public record MinutesConfirmedEvent(long meetingId, long roomId) {
}
