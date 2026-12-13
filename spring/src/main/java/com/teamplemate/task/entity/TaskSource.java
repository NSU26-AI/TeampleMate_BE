/* 할 일이 어디서 생겼는지(ERD tasks.source). 이름이 그대로 DB 문자열이다. */
package com.teamplemate.task.entity;

public enum TaskSource {
    /** 과제 계획에서 만든 업무. */
    PLAN,
    /** 회의록 확정에서 만든 업무. */
    MEETING,
    /** 팀원이 직접 추가한 업무. */
    MANUAL
}
