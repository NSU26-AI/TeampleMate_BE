/* 규칙 제안 상태(ERD rule_proposals.status). 상수 이름이 DB에 문자열로 저장되므로 이름을 바꾸면 CHECK 제약과 어긋난다. */
package com.teamplemate.complaint.entity;

public enum ProposalStatus {
    DRAFT, REVIEW_FAILED, REVIEW_PASSED, AWAITING_APPROVAL, APPROVED, REJECTED, EXPIRED, PUBLISHED, HELD
}
