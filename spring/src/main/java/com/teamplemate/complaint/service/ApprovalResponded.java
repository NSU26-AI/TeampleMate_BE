/*
 * 제보자가 확인 카드에 답했다(승인·거절 모두). 멈춰 둔 에이전트 실행을 재개하는 쪽(다음 이슈)이 받는다.
 * 만료는 제보자의 응답이 아니라서 내지 않는다. 문구나 제보자 정보는 담지 않는다.
 */
package com.teamplemate.complaint.service;

import com.teamplemate.complaint.entity.ApprovalStatus;

/** @param decision APPROVED 또는 REJECTED */
public record ApprovalResponded(long roomId, long proposalId, long approvalId, ApprovalStatus decision) {
}
