/*
 * 제보자에게 받는 게시 동의(승인 카드)의 상태(F-20).
 *
 * 누가 쓰나: RulePublishPolicy 가 게시 가능 여부를 판단할 때 읽는다.
 * 값은 openapi.json 의 Approval.status, ERD 의 proposal_approvals.status 와 글자까지 같아야 한다.
 * (응답과 DB 에 이름 그대로 나가므로 상수 이름을 바꾸면 계약이 깨진다.)
 */
package com.teamplemate.complaint.service;

/** 승인 요청 한 건의 상태. */
public enum ApprovalStatus {
    /** 확인 카드를 보냈고 아직 답이 없다. */
    PENDING,
    /** 제보자가 게시에 동의했다. */
    APPROVED,
    /** 제보자가 거절했다. 게시하지 않는다. */
    REJECTED,
    /** 요청 후 24시간 안에 답이 없어 종료했다. 게시하지 않는다. */
    EXPIRED
}
