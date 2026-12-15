package com.teamplemate.assignment.dto;

import com.teamplemate.assignment.entity.AssignmentState;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public record AssignmentResponse(String id, AssignmentState state, int version,
        AssignmentContent draft, AssignmentConfirm confirmed) {
    public record AssignmentContent(String title, String goal, Instant deadlineAt,
            List<Deadline> intermediateDeadlines, List<Deliverable> deliverables, List<Rubric> rubricItems) { }
    public record Deadline(String title, Instant dueAt) { }
    public record Deliverable(String id, String title, String description) { }
    public record Rubric(String id, String title, BigDecimal points, String criteria) { }
}
