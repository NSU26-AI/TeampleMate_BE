/*
 * 할 일 하나를 가리키는 내부 도구 요청 본문(openapi Operation92Request, Operation94Request).
 * A092 get_task_detail과 A094 rank_assignees가 받는다. AI 서버가 도구 인자에 runId, roomId를 합쳐 보낸다.
 */
package com.teamplemate.task.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/** runId는 아직 검증에 쓰지 않는다(agent_runs가 없다). 형식만 확인한다. */
public record TaskToolRequest(
        @NotNull @Pattern(regexp = ID) String runId,
        @NotNull @Pattern(regexp = ID) String roomId,
        @NotNull @Pattern(regexp = ID) String taskId) {

    // 문자열 BIGINT ID. 18자리까지면 long 범위를 넘지 않는다
    private static final String ID = "[1-9][0-9]{0,17}";

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절, TaskInput과 같은 방식). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
