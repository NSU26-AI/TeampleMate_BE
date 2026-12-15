package com.teamplemate.job.service;

import com.teamplemate.job.entity.AsyncJob;
import com.teamplemate.job.repository.JobRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.time.Clock;
import java.util.Set;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AssignmentJobService {
    private static final Set<String> ERRORS = Set.of("EXTRACTION_FAILED", "DEPENDENCY_UNAVAILABLE", "INTERNAL_ERROR");
    private final JobRepository jobs;
    private final Clock clock;
    public AssignmentJobService(JobRepository jobs, Clock clock) { this.jobs = jobs; this.clock = clock; }

    @Transactional
    public long queue(long userId, long roomId, long assignmentId) {
        return jobs.saveAndFlush(AsyncJob.assignment(userId, roomId, assignmentId)).getId();
    }

    @Transactional(readOnly = true)
    public boolean hasPending(long roomId, long assignmentId) {
        return jobs.existsByRoomIdAndKindAndResourceIdAndStatusIn(roomId, AsyncJob.Kind.ASSIGNMENT_PARSE,
                assignmentId, List.of(AsyncJob.Status.QUEUED, AsyncJob.Status.RUNNING));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Claim claim(long jobId) {
        var job = jobs.lockById(jobId).filter(j -> j.kind() == AsyncJob.Kind.ASSIGNMENT_PARSE)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!job.begin(clock.instant())) return null;
        return new Claim(job.getId(), job.ownerUserId(), job.roomId(), job.resourceId());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Claim running(long jobId) {
        var job = jobs.lockById(jobId).filter(j -> j.kind() == AsyncJob.Kind.ASSIGNMENT_PARSE)
                .filter(j -> j.status() == AsyncJob.Status.RUNNING)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        return new Claim(job.getId(), job.ownerUserId(), job.roomId(), job.resourceId());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void succeed(long jobId) { find(jobId).succeed(clock.instant()); }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void fail(long jobId, String code) {
        find(jobId).fail(code != null && ERRORS.contains(code) ? code : "INTERNAL_ERROR", clock.instant());
    }

    private AsyncJob find(long jobId) {
        return jobs.lockById(jobId).filter(j -> j.kind() == AsyncJob.Kind.ASSIGNMENT_PARSE)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
    }
    public record Claim(long jobId, long userId, long roomId, Long assignmentId) { }
}
