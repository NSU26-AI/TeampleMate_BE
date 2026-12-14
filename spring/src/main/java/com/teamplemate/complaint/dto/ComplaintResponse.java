/*
 * 내 고충 한 건의 응답(openapi Complaint). 제보자 본인에게만 나간다(A074, A075).
 * 원문, 원문 메시지 ID, 확인 근거(verificationSnapshot)는 담지 않는다.
 */
package com.teamplemate.complaint.dto;

import java.time.OffsetDateTime;

/**
 * ID는 문자열이다. 없는 값은 null로 나간다.
 *
 * @param category     분류 전에는 UNCLASSIFIED
 * @param mySummary    에이전트에게 주는 최소 요약. 분류 전에는 null
 * @param approvalId   게시 전 확인(A076)을 기다리는 중일 때만 있다
 * @param resultVoteId 규칙 투표가 게시된 뒤에만 있다
 * @param nextCheckAt  미확인 고충을 다시 확인할 시각(UTC offset 포함)
 */
public record ComplaintResponse(String id, String category, String status, String mySummary, String approvalId,
        String resultVoteId, OffsetDateTime nextCheckAt) {
}
