/* 투표 종류(ERD votes.kind). 상수 이름이 DB에 저장되므로 바꾸면 CHECK 제약과 어긋난다. */
package com.teamplemate.vote.entity;

public enum VoteKind {
    MEETING_TIME, REASSIGN, TEAM_RULE
}
