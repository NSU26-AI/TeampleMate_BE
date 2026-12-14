/* 고충 처리 상태(ERD complaints.status). 상수 이름이 DB에 문자열로 저장되므로 이름을 바꾸면 CHECK 제약과 어긋난다. */
package com.teamplemate.complaint.entity;

public enum ComplaintStatus {
    RECEIVED, VERIFIED, UNVERIFIED, REVIEWING, AWAITING_APPROVAL, APPROVED, REJECTED, EXPIRED, PUBLISHED, RESOLVED
}
