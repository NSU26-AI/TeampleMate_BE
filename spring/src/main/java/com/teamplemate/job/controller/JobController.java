package com.teamplemate.job.controller;

import com.teamplemate.job.dto.JobResponse;
import com.teamplemate.job.service.JobQueryService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/jobs")
public class JobController {
    private final JobQueryService jobs;
    public JobController(JobQueryService jobs) { this.jobs = jobs; }

    @GetMapping("/{jobId}")
    public JobResponse get(@AuthenticationPrincipal Jwt jwt, @PathVariable String jobId) {
        return jobs.get(Long.parseLong(jwt.getSubject()), jobId);
    }
}
