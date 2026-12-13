/* 담당 제안 상태(ERD task_assignments.status). PROPOSED → ACCEPTED/REJECTED, ACCEPTED → SUPERSEDED. */
package com.teamplemate.task.entity;

public enum AssignmentStatus {
    /** 제안했고 아직 응답이 없음. */
    PROPOSED,
    /** 후보가 수락함. 업무의 현재 담당이다. */
    ACCEPTED,
    /** 후보가 거절함. */
    REJECTED,
    /** 다른 사람이 수락해 담당이 넘어감. */
    SUPERSEDED
}
