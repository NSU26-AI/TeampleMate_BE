/* 업무 이력의 종류(ERD task_events.kind). 기여 리포트가 이 값으로 집계하므로 이름을 바꾸지 않는다. */
package com.teamplemate.task.entity;

public enum TaskEventKind {
    CREATED,
    ASSIGNED,
    STEP_CHECKED,
    STEP_UNCHECKED,
    COMPLETED,
    REOPENED,
    DUE_CHANGED,
    HANDED_OVER,
    SCOPE_REDUCED,
    /** ERD에 없는 추가 값: 내용·평가 연결·단계 구성 변경(사용자 승인). */
    EDITED
}
