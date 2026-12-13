/* 팔로업 답장의 분류(PRD, ERD followups.reply_class). 상수 이름이 DB에 문자열로 저장되므로 이름을 바꾸면 CHECK 제약과 어긋난다. */
package com.teamplemate.conversation.entity;

public enum ReplyClass {
    DONE, PROGRESS, BLOCKED, CANNOT
}
