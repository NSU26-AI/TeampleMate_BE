/*
 * 게시 전 확인 카드 응답(openapi Approval). 제보자 본인(A076·A077)과 에이전트(A108)에게만 나간다.
 * 고충 ID, 제보자 ID, 검토 결과, 근거는 넣지 않는다.
 */
package com.teamplemate.complaint.dto;

import com.teamplemate.complaint.entity.ProposalApproval;
import com.teamplemate.complaint.entity.RuleProposal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * @param id        승인 요청 ID(문자열 BIGINT)
 * @param status    PENDING, APPROVED, REJECTED, EXPIRED
 * @param expiresAt 응답 기한(UTC offset 포함)
 */
public record ApprovalResponseDto(String id, int proposalVersion, String text, List<String> options,
        String contentHash, String status, OffsetDateTime expiresAt) {

    /** 문구와 선택지는 승인 대상인 제안에서 읽는다. 승인 요청 뒤에는 제안 내용이 바뀌지 않는다. */
    public static ApprovalResponseDto of(ProposalApproval approval, RuleProposal proposal) {
        return new ApprovalResponseDto(String.valueOf(approval.getId()), approval.getProposalVersion(),
                proposal.getText(), proposal.getOptions(), approval.getContentHash(), approval.getStatus().name(),
                approval.getExpiresAt().atOffset(ZoneOffset.UTC));
    }

    // MVC가 DEBUG 로그에 응답을 찍는다. 게시 전 문구와 선택지는 남기지 않는다(CLAUDE.md 7절)
    @Override
    public String toString() {
        return "ApprovalResponseDto[id=" + id + ", status=" + status + "]";
    }
}
