/*
 * A104·A107·A108 요청 본문(openapi ProposalKey + 선택 항목 reasonSummary). 어느 제안의 어느 버전을 검토할지만 받는다.
 * passed 같은 판정 값은 받지 않는다. 매니저가 판정 결과를 직접 제출할 수 없다(API 명세 A107).
 */
package com.teamplemate.complaint.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.teamplemate.shared.agent.ToolRequest;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record ProposalKeyRequest(
        @NotNull @Pattern(regexp = ID) String roomId,
        @NotNull @Pattern(regexp = ID) String runId,
        @NotNull @Pattern(regexp = ID) String proposalId,
        @NotNull @Min(1) Integer version,
        @NotBlank String contentHash,
        @Size(max = 500) String reasonSummary) implements ToolRequest {

    // 문자열 BIGINT ID. 18자리까지면 long 범위를 넘지 않는다
    private static final String ID = "[1-9][0-9]{0,17}";

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }

    // DEBUG 로그에 AI가 쓴 문장(reasonSummary)이 남지 않게 ID와 버전만 적는다
    @Override
    public String toString() {
        return "ProposalKeyRequest[roomId=" + roomId + ", runId=" + runId + ", proposalId=" + proposalId
                + ", version=" + version + "]";
    }
}
