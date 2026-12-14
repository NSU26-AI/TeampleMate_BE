/*
 * 기여 리포트 한 버전의 응답(openapi Report, additionalProperties=false).
 * 엔티티를 직렬화하지 않고 서비스가 이 DTO로 옮겨 담는다. 시각은 offset이 포함된 ISO 8601이다.
 */
package com.teamplemate.report.dto;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

public record Report(String id, int version, String contentHash, String status, String courseName,
        String teamName, LocalDate periodStart, LocalDate periodEnd, OffsetDateTime snapshotAt,
        List<ReportMember> members, String pdfFileId) {
}
