/* 규칙 제안의 출처(ERD rule_proposals.source). 팀 응답에는 넣지 않는다. 상수 이름이 DB에 문자열로 저장되므로 이름을 바꾸면 CHECK 제약과 어긋난다. */
package com.teamplemate.complaint.entity;

public enum ProposalSource {
    COMPLAINT, DATA_PATTERN
}
