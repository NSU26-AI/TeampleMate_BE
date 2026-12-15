package com.teamplemate.assignment.service;

import com.teamplemate.job.service.AssignmentJobService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@ConditionalOnProperty(name = "teamplemate.assignment.auto-start", havingValue = "true", matchIfMissing = true)
public class AssignmentQueuedListener {
    private static final Logger log = LoggerFactory.getLogger(AssignmentQueuedListener.class);
    private final AssignmentWorker worker;
    private final AssignmentJobService jobs;
    public AssignmentQueuedListener(AssignmentWorker worker, AssignmentJobService jobs) { this.worker = worker; this.jobs = jobs; }
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onQueued(AssignmentQueued event) {
        try { worker.execute(event.jobId()); }
        catch (TaskRejectedException ex) {
            try { jobs.fail(event.jobId(), "DEPENDENCY_UNAVAILABLE"); }
            catch (RuntimeException failure) { log.warn("과제 추출 작업 거절 상태 저장에 실패했습니다. jobId={}", event.jobId()); }
        }
    }
}
