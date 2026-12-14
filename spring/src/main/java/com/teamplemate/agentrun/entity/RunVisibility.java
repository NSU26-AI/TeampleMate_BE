/* 실행 기록의 공개 범위(ERD agent_runs.visibility). 상수 이름이 DB에 문자열로 저장되므로 이름을 바꾸면 CHECK 제약과 어긋난다. */
package com.teamplemate.agentrun.entity;

public enum RunVisibility {
    TEAM, PRIVATE
}
