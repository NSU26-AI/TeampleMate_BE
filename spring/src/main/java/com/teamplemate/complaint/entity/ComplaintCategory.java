/* 고충 유형(ERD complaints.category). 상수 이름이 DB에 문자열로 저장되므로 이름을 바꾸면 CHECK 제약과 어긋난다. */
package com.teamplemate.complaint.entity;

public enum ComplaintCategory {
    ATTENDANCE, DELAY, WORKLOAD, NO_RESPONSE, UNVERIFIABLE
}
