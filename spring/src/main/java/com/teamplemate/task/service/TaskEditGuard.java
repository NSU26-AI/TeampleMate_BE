/*
 * A059, A061, A062가 함께 쓰는 "이 업무를 지금 고쳐도 되는가" 확인.
 * TaskEditService와 TaskChecklistService가 자기 쓰기 트랜잭션의 맨 처음에 부른다.
 * 무엇을 부르나: TaskRepository(행 잠금), TaskAssignmentRepository(현재 담당자).
 */
package com.teamplemate.task.service;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.CurrentMemberPort.CurrentMember;
import com.teamplemate.task.entity.Task;
import com.teamplemate.task.entity.TaskAssignment;
import com.teamplemate.task.repository.TaskAssignmentRepository;
import com.teamplemate.task.repository.TaskRepository;
import org.springframework.stereotype.Component;

@Component
class TaskEditGuard {

    private final TaskRepository tasks;
    private final TaskAssignmentRepository assignments;

    TaskEditGuard(TaskRepository tasks, TaskAssignmentRepository assignments) {
        this.tasks = tasks;
        this.assignments = assignments;
    }

    /**
     * 업무 행을 잠그고(SELECT ... FOR UPDATE) 확인한 뒤 돌려준다. 잠금이 첫 조회여야
     * 기다리는 동안 바뀐 담당·version을 놓치지 않는다. 호출자의 트랜잭션 안에서만 부른다.
     *
     * @param actor   요청자. 현재 수락한 담당자이거나 방장이어야 한다(응답 전 제안 대상은 아니다)
     * @param version 요청자가 보고 있던 업무의 version
     * @throws ApiException 이 방에 없는 업무면 RESOURCE_NOT_FOUND, 권한이 없으면 FORBIDDEN,
     *                      취소된 업무면 INVALID_STATE, version이 다르면 VERSION_CONFLICT
     */
    Task lockForEdit(long roomId, long taskId, CurrentMember actor, int version) {
        Task task = tasks.findForUpdate(taskId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!actor.owner() && !isAssignee(task, actor.memberId())) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        task.requireOpen();
        if (task.getVersion() != version) {
            throw new ApiException(ErrorCode.VERSION_CONFLICT);
        }
        return task;
    }

    /**
     * 담당자 본인만 할 수 있는 변경을 위해 업무 행을 잠근다. 방장이어도 담당자가 아니면 거절한다.
     * lockForEdit처럼 호출자의 트랜잭션 안에서 부른다.
     *
     * @throws ApiException 이 방에 없는 업무면 RESOURCE_NOT_FOUND, 현재 담당자가 아니거나 취소된 업무면
     *                      INVALID_STATE
     */
    Task lockForAssignee(long roomId, long taskId, long memberId) {
        Task task = tasks.findForUpdate(taskId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!isAssignee(task, memberId)) {
            throw new ApiException(ErrorCode.INVALID_STATE, "지금 이 할 일의 담당자가 아닙니다.");
        }
        task.requireOpen();
        return task;
    }

    private boolean isAssignee(Task task, long memberId) {
        Long assignmentId = task.getCurrentAssignmentId();
        return assignmentId != null && assignments.findById(assignmentId)
                .map(TaskAssignment::getMemberId)
                .filter(assignee -> assignee == memberId)
                .isPresent();
    }
}
