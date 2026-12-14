/*
 * A081 요청 본문(openapi ReportInput, additionalProperties=false).
 * 서비스가 원본 JsonNode를 이 타입으로 바꿀 때 미정의 필드, 빈 courseName,
 * 기간 역전(periodStart > periodEnd)을 400 VALIDATION_ERROR로 거절한다.
 * 멱등 본문 비교에도 이 record를 쓴다(같은 키에 다른 본문이면 409 IDEMPOTENCY_KEY_REUSED).
 */
package com.teamplemate.report.dto;

import java.time.LocalDate;

public record ReportInput(String courseName, LocalDate periodStart, LocalDate periodEnd) {
}
