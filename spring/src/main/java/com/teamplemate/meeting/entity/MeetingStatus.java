package com.teamplemate.meeting.entity;

/** 회의 진행 상태(ERD meetings.status). DB의 CHECK 제약과 같은 값이다. */
public enum MeetingStatus {
    DRAFT, VOTING, SCHEDULED, PROCESSING, COMPLETED, CANCELLED
}
