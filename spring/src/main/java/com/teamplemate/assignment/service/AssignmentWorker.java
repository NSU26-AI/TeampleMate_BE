package com.teamplemate.assignment.service;

import com.teamplemate.job.service.AssignmentJobService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

@Component
public class AssignmentWorker {
    private static final Logger log = LoggerFactory.getLogger(AssignmentWorker.class);
    private final AssignmentWorkService work;
    private final AssignmentJobService jobs;
    public AssignmentWorker(AssignmentWorkService work, AssignmentJobService jobs) { this.work = work; this.jobs = jobs; }

    @Async("assignmentExecutor")
    public void execute(long jobId) {
        try {
            var source = work.claim(jobId);
            if (source.isEmpty()) return;
            work.extract(jobId, source.get());
        } catch (com.teamplemate.shared.error.ApiException ex) {
            fail(jobId, ex.code() == com.teamplemate.shared.error.ErrorCode.EXTRACTION_FAILED
                    ? "EXTRACTION_FAILED" : ex.code() == com.teamplemate.shared.error.ErrorCode.DEPENDENCY_UNAVAILABLE
                    ? "DEPENDENCY_UNAVAILABLE" : "INTERNAL_ERROR");
        } catch (RuntimeException ex) { fail(jobId, "INTERNAL_ERROR"); }
    }

    private void fail(long jobId, String code) {
        try { jobs.fail(jobId, code); }
        catch (RuntimeException ex) { log.warn("과제 추출 작업 실패 상태 저장에 실패했습니다. jobId={}", jobId); }
    }
}
