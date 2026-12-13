/* 체크리스트 한 단계의 응답(openapi TaskStep). TaskResponse 안에 담긴다. */
package com.teamplemate.task.dto;

import com.teamplemate.task.entity.TaskStep;
import java.time.Instant;

/** 체크하지 않은 단계는 completedAt과 completedByMemberId가 null이다. */
public record TaskStepResponse(String id, String text, int position, Instant completedAt,
        String completedByMemberId) {

    public static TaskStepResponse of(TaskStep step) {
        Long completedBy = step.getCompletedByMemberId();
        return new TaskStepResponse(String.valueOf(step.getId()), step.getText(), step.getPosition(),
                step.getCompletedAt(), completedBy == null ? null : String.valueOf(completedBy));
    }
}
