/*
 * A083 요청 본문(openapi ReportExplanation, additionalProperties=false, 둘 다 필수).
 * contentHash는 본인이 본 집계본의 해시, explanation은 본인 설명(최대 500자)이다.
 * 서비스가 원본 JsonNode를 이 타입으로 바꿀 때 미정의 필드, 누락, 500자 초과를 400으로 거절한다.
 */
package com.teamplemate.report.dto;

public record ReportExplanation(String contentHash, String explanation) {
}
