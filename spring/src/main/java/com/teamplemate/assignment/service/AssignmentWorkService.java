package com.teamplemate.assignment.service;

import com.teamplemate.assignment.entity.AssignmentState;
import com.teamplemate.assignment.port.AssignmentExtractionPort;
import com.teamplemate.assignment.port.AssignmentSourcePort;
import com.teamplemate.assignment.repository.AssignmentRepository;
import com.teamplemate.job.service.AssignmentJobService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class AssignmentWorkService {
    private final AssignmentJobService jobs;
    private final AssignmentRepository assignments;
    private final AssignmentSourcePort sources;
    private final AssignmentExtractionPort extraction;
    private final JsonMapper json;
    public AssignmentWorkService(AssignmentJobService jobs, AssignmentRepository assignments,
            AssignmentSourcePort sources, AssignmentExtractionPort extraction, JsonMapper json) {
        this.jobs = jobs; this.assignments = assignments; this.sources = sources; this.extraction = extraction; this.json = json;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<Source> claim(long jobId) {
        var claim = jobs.claim(jobId);
        if (claim == null || claim.assignmentId() == null) return Optional.empty();
        var assignment = assignments.lockById(claim.assignmentId()).orElseThrow();
        if (assignment.roomId() != claim.roomId() || assignment.state() != AssignmentState.DRAFT) return Optional.empty();
        return Optional.of(new Source(claim.roomId(), claim.assignmentId(), assignment.sourceFileIds(), assignment.sourceText()));
    }

    public void extract(long jobId, Source source) {
        var documents = sources.read(source.roomId(), source.fileIds());
        var result = extraction.extract(source.text(), documents);
        store(jobId, source.assignmentId(), json.writeValueAsString(result));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void store(long jobId, long assignmentId, String result) {
        var job = jobs.running(jobId);
        if (job.assignmentId() != assignmentId) return;
        var assignment = assignments.lockById(assignmentId).orElseThrow();
        if (assignment.state() != AssignmentState.DRAFT) return;
        assignment.storeParsedResult(result);
        assignments.flush();
        jobs.succeed(jobId);
    }

    public record Source(long roomId, long assignmentId, java.util.List<Long> fileIds, String text) {
        public Source { fileIds = java.util.List.copyOf(fileIds); }
        @Override public String toString() { return "AssignmentSource[redacted]"; }
    }
}
