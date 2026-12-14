/* 에이전트 실행의 상태(ERD agent_runs.status). 상수 이름이 DB에 문자열로 저장되므로 이름을 바꾸면 CHECK 제약과 어긋난다. */
package com.teamplemate.agentrun.entity;

public enum RunStatus {
    QUEUED, RUNNING, INTERRUPTED, SUCCEEDED, FAILED, LIMITED
}
