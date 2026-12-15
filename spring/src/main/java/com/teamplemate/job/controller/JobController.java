package com.teamplemate.job.controller;

import com.teamplemate.job.dto.JobResponse;
import com.teamplemate.job.service.JobQueryService;
import com.teamplemate.job.service.JobRetryService;
import com.teamplemate.timetable.dto.Accepted;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/jobs")
public class JobController {
    private final JobQueryService jobs;
    private final JobRetryService retries;
    public JobController(JobQueryService jobs, JobRetryService retries) { this.jobs = jobs; this.retries = retries; }

    @PostMapping("/{jobId}/retries")
    public ResponseEntity<Accepted> retry(@AuthenticationPrincipal Jwt jwt, @PathVariable String jobId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody(required = false) byte[] body) {
        var result = retries.retry(Long.parseLong(jwt.getSubject()), jobId, key, body);
        return ResponseEntity.status(result.status()).body(result.body());
    }

    @GetMapping("/{jobId}")
    public JobResponse get(@AuthenticationPrincipal Jwt jwt, @PathVariable String jobId) {
        return jobs.get(Long.parseLong(jwt.getSubject()), jobId);
    }
}
