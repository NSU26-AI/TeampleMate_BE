/*
 * 규칙 제안 응답(openapi Proposal). 문구의 출처, 연결된 고충, 근거는 넣지 않는다(CLAUDE.md 6절).
 */
package com.teamplemate.complaint.dto;

import com.teamplemate.complaint.entity.RuleProposal;

/** @param id 문자열 BIGINT ID */
public record ProposalResponse(String id, int version, String contentHash, String status) {

    public static ProposalResponse of(RuleProposal proposal) {
        return new ProposalResponse(String.valueOf(proposal.getId()), proposal.getVersion(),
                proposal.getContentHash(), proposal.getStatus().name());
    }
}
