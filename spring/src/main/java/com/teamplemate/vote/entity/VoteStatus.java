/* 투표 상태(ERD votes.status). OPEN → CLOSED → APPLIED, 적용할 수 없으면 CANCELLED. */
package com.teamplemate.vote.entity;

public enum VoteStatus {
    OPEN, CLOSED, APPLIED, CANCELLED
}
