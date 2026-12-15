package com.teamplemate.job.service;

import com.teamplemate.job.dto.JobResponse;
import com.teamplemate.job.entity.AsyncJob;
import com.teamplemate.job.repository.JobRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.user.service.UserService;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class JobQueryService {
    private static final Set<String> PUBLIC_STAGES = Set.of("CONVERT", "STT", "EXTRACT", "ASSIGN");
    private static final Set<String> PUBLIC_ERRORS = Set.of("EXTRACTION_FAILED", "NO_VALID_CONTENT",
            "DEPENDENCY_UNAVAILABLE", "INTERNAL_ERROR");
    private final JobRepository jobs;
    private final UserService users;

    public JobQueryService(JobRepository jobs, UserService users) {
        this.jobs = jobs;
        this.users = users;
    }

    @Transactional(readOnly = true)
    public JobResponse get(long userId, String rawId) {
        long jobId = id(rawId);
        users.requireActive(userId);
        var job = jobs.findByIdAndOwnerUserId(jobId, userId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (job.kind() != AsyncJob.Kind.TIMETABLE_PARSE || job.roomId() != null) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        boolean failed = job.status() == AsyncJob.Status.FAILED;
        String error = failed ? publicError(job.errorCode()) : null;
        String stage = job.status() != AsyncJob.Status.QUEUED && job.stage() != null
                && PUBLIC_STAGES.contains(job.stage()) ? job.stage() : null;
        String resourceId = job.resourceId() == null ? null : job.resourceId().toString();
        return new JobResponse(job.getId().toString(), job.kind().name(), job.status().name(), stage,
                resourceId == null ? null : "TIMETABLE", resourceId, error, failed && resourceId != null);
    }

    private static String publicError(String code) {
        return code != null && PUBLIC_ERRORS.contains(code) ? code : "INTERNAL_ERROR";
    }

    private static long id(String raw) {
        try {
            if (raw == null || !raw.matches("[1-9][0-9]{0,18}")) throw new NumberFormatException();
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) { throw new ApiException(ErrorCode.VALIDATION_ERROR); }
    }
}
