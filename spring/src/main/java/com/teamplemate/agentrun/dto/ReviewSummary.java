/*
 * 판단 기록에 담는 검토 결과(openapi ReviewSummary). 문구, 제안 ID, 근거는 담지 않는다.
 *
 * 누가 만드나: ReviewSummaryPort의 구현(complaint 도메인). 누가 받나: TraceResponse.
 */
package com.teamplemate.agentrun.dto;

/**
 * @param passed         독립 검토를 통과했는지
 * @param reasonCategory 첫 번째 실패 사유 코드. 통과했으면 null
 */
public record ReviewSummary(boolean passed, String reasonCategory) {
}
