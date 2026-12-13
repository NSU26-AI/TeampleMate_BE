/*
 * 할 일 응답(openapi Task). TaskQueryService가 만들고 TaskController가 그대로 돌려준다.
 * 엔티티를 직렬화하지 않으려고 따로 둔다(CLAUDE.md 6절). ID는 문자열이다.
 */
package com.teamplemate.task.dto;

import com.teamplemate.task.entity.Task;
import com.teamplemate.task.entity.TaskStatus;
import java.time.Instant;
import java.util.List;

/** overdue, progressPercent, assigneeMemberId는 조회할 때 계산한 값이다. */
public record TaskResponse(String id, String roomId, String title, String description, Instant dueAt,
        TaskStatus status, boolean overdue, int version, String assigneeMemberId, int progressPercent,
        List<TaskStepResponse> steps, List<String> rubricItemIds, String milestoneId, int estimatedMinutes,
        List<String> requiredSkills) {

    public static TaskResponse of(Task task, Long assigneeMemberId, boolean overdue, int progressPercent,
            List<TaskStepResponse> steps, List<Long> rubricItemIds) {
        return new TaskResponse(String.valueOf(task.getId()), String.valueOf(task.getRoomId()), task.getTitle(),
                task.getDescription(), task.getDueAt(), task.getStatus(), overdue, task.getVersion(),
                id(assigneeMemberId), progressPercent, steps,
                rubricItemIds.stream().map(String::valueOf).toList(), id(task.getMilestoneId()),
                task.getEstimatedMinutes(), task.getRequiredSkills());
    }

    private static String id(Long value) {
        return value == null ? null : String.valueOf(value);
    }
}
