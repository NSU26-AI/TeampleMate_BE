/*
 * A102 create_reassign_vote의 요청 본문(openapi Operation102Request, ReassignVote, VoteOptionInput).
 * TaskToolController가 받아 ReassignVoteService에 넘긴다.
 *
 * 여기서는 형식(ID, ISO 8601, 길이, 모르는 필드)만 확인한다. 동작과 매개변수의 조합, 선택지 3종 각 1개 규칙은
 * ReassignVotePort의 record가 검사하고, 할 일과 맞는지는 서비스가 확인한다.
 */
package com.teamplemate.task.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.teamplemate.shared.agent.ToolRequest;
import com.teamplemate.task.service.TaskCreationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public record ReassignVoteRequest(
        @NotNull @Pattern(regexp = ReassignVoteRequest.ID) String runId,
        @NotNull @Pattern(regexp = ReassignVoteRequest.ID) String roomId,
        @NotNull @Valid Vote vote,
        @Size(max = 500) String reasonSummary) implements ToolRequest {

    // 문자열 BIGINT ID. 18자리까지면 long 범위를 넘지 않는다
    static final String ID = "[1-9][0-9]{0,17}";

    /** 정의하지 않은 필드가 오면 거절한다(400). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }

    /** openapi ReassignVote. 선택지 개수(3개)는 서비스가 만드는 Options가 검사한다. */
    public record Vote(
            @NotNull @Pattern(regexp = ID) String taskId,
            @NotNull @JsonDeserialize(using = StrictJson.IsoDateTime.class) OffsetDateTime closesAt,
            @NotNull List<@NotNull @Valid Option> options) {

        @JsonAnySetter
        void rejectUnknown(String name, Object value) {
            throw new IllegalArgumentException("정의되지 않은 필드입니다.");
        }
    }

    /**
     * openapi VoteOptionInput. 매개변수는 모두 선택이고, 동작에 맞지 않는 조합은 서비스에서 400이 된다.
     * action은 문자열로 받는다. 재배분에 쓸 수 없는 값(ADOPT_RULE 포함)도 서비스에서 400이 된다.
     */
    public record Option(
            @NotBlank @Size(max = 300) String label,
            @NotNull String action,
            @JsonDeserialize(using = StrictJson.IsoDateTime.class) OffsetDateTime newDueAt,
            @Pattern(regexp = ID) String targetMemberId,
            List<@NotNull @Pattern(regexp = ID) String> remainingStepIds,
            List<@NotNull @Size(min = 1, max = TaskCreationService.MAX_STEP_TEXT_LENGTH) String> newStepTexts) {

        @JsonAnySetter
        void rejectUnknown(String name, Object value) {
            throw new IllegalArgumentException("정의되지 않은 필드입니다.");
        }
    }
}
