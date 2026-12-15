/*
 * A084 요청 본문(openapi ReportConfirm, additionalProperties=false, contentHash 필수).
 * contentHash는 본인이 확인한 집계본의 해시다. 현재 스냅샷의 해시와 다르면 409 VERSION_CONFLICT.
 */
package com.teamplemate.report.dto;

public record ReportConfirm(String contentHash) {
}
