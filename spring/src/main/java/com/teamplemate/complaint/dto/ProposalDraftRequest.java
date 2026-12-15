/*
 * A106 요청 본문(openapi ProposalDraftInput). ToolRequest를 구현하지 않는다(16개 도구 밖이라 한도를 쓰지 않는다).
 */
package com.teamplemate.complaint.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.teamplemate.complaint.entity.ProposalSource;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * @param complaintId COMPLAINT이면 필수, DATA_PATTERN이면 없어야 한다
 * @param options     투표 선택지 2~3개
 * @param evidenceIds openapi의 필수 항목이라 받지만 쓰지 않는다. 근거는 서버가 다시 조회한다
 */
public record ProposalDraftRequest(
        @NotNull @Pattern(regexp = ID) String roomId,
        @NotNull @Pattern(regexp = ID) String runId,
        @Pattern(regexp = ID) String complaintId,
        @NotNull ProposalSource source,
        @NotBlank @Size(max = 300) String text,
        @NotNull @Size(min = 2, max = 3) List<@NotBlank @Size(max = 300) String> options,
        @NotNull List<@NotNull @Pattern(regexp = ID) String> evidenceIds) {

    // 문자열 BIGINT ID. 18자리까지면 long 범위를 넘지 않는다
    private static final String ID = "[1-9][0-9]{0,17}";

    // MVC가 DEBUG 로그에 찍는다. 검토 전 문구와 선택지, 고충 연결을 뺀다(CLAUDE.md 7절)
    @Override
    public String toString() {
        return "ProposalDraftRequest[roomId=" + roomId + ", runId=" + runId + "]";
    }

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
