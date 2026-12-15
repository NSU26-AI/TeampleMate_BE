/* 당선 선택지를 정한 방법(ERD votes.resolution). */
package com.teamplemate.vote.entity;

public enum VoteResolution {
    /** 단독 최다 득표. */
    MAJORITY,
    /** 동률이라 방장이 고름. */
    TIE_OWNER,
    /** 무투표라 방장이 고름. */
    NO_VOTES_OWNER
}
