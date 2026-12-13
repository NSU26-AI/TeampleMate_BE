/* 메시지의 공개 범위(ERD messages.visibility). 상수 이름이 DB에 문자열로 저장되므로 이름을 바꾸면 CHECK 제약과 어긋난다. */
package com.teamplemate.conversation.entity;

public enum Visibility {
    TEAM, PRIVATE
}
