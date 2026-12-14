/*
 * A082~A084 조회·설명·확인 엔드포인트는 ReportConfirmService에 위임한다.
 * A081 POST /api/v1/rooms/{roomId}/reports 기여 집계 스냅샷 생성(OWNER). 본문은 JsonNode로 받아
 * 서비스가 권한 -> 상태 -> 형식 순서로 검사하게 한다. 응답은 서비스가 돌려준 상태 코드(201)와 본문을 그대로 쓴다.
 */
package com.teamplemate.report.controller;

import com.teamplemate.report.dto.Report;
import com.teamplemate.report.service.ReportConfirmService;
import com.teamplemate.report.service.ReportService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/reports")
public class ReportController {

    private final ReportService reports;
    private final ReportConfirmService confirms;

    public ReportController(ReportService reports, ReportConfirmService confirms) {
        this.reports = reports;
        this.confirms = confirms;
    }

    /** A082 리포트 조회. */
    @GetMapping("/{reportId}")
    public Report get(@PathVariable String roomId, @PathVariable String reportId) {
        return confirms.get(roomId, reportId);
    }

    /** A083 본인 설명 수정(Idempotency-Key 없음, 명세에 없다). */
    @PutMapping("/{reportId}/my-explanation")
    public Report explain(@PathVariable String roomId, @PathVariable String reportId,
            @RequestBody(required = false) JsonNode body) {
        return confirms.explain(roomId, reportId, body);
    }

    /** A084 본인 확인(Idempotency-Key 없음, 명세에 없다). */
    @PutMapping("/{reportId}/my-confirmation")
    public Report confirm(@PathVariable String roomId, @PathVariable String reportId,
            @RequestBody(required = false) JsonNode body) {
        return confirms.confirm(roomId, reportId, body);
    }

    @PostMapping
    public ResponseEntity<Report> create(@PathVariable String roomId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody(required = false) JsonNode body) {
        var response = reports.create(roomId, body, key);
        return ResponseEntity.status(response.status()).body(response.body());
    }
}
