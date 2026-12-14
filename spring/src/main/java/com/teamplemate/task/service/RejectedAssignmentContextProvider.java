/*
 * ASSIGNMENT_REJECTED 실행의 문맥 제공자: 담당을 거절한 제안의 할 일과 거절한 사람을 AI에 넘긴다(이슈 #34 작업 7).
 *
 * 키 = 담당 제안(task_assignments) ID. 값 = {taskId, memberId(제안을 받아 거절한 사람)}.
 * 누가 부르나: AgentRunService.claim. 무엇을 부르나: task의 TaskAssignmentRepository, TaskRepository.
 * 제안의 할 일이 이 방 것이 아니면 존재 여부를 숨기려고 빈 맵을 돌려준다.
 */
package com.teamplemate.task.service;

import com.teamplemate.agentrun.service.TriggerContextProvider;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.task.repository.TaskAssignmentRepository;
import com.teamplemate.task.repository.TaskRepository;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class RejectedAssignmentContextProvider implements TriggerContextProvider {

    private final TaskAssignmentRepository assignments;
    private final TaskRepository tasks;

    public RejectedAssignmentContextProvider(TaskAssignmentRepository assignments, TaskRepository tasks) {
        this.assignments = assignments;
        this.tasks = tasks;
    }

    @Override
    public boolean supports(TriggerType trigger) {
        return trigger == TriggerType.ASSIGNMENT_REJECTED;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, String> contextFor(long roomId, String triggerKey) {
        long offerId;
        try {
            offerId = Long.parseLong(triggerKey);
        } catch (NumberFormatException e) {
            return Map.of();
        }
        return assignments.findById(offerId)
                // 제안의 할 일이 이 방에 있어야 한다(방 경계)
                .filter(offer -> tasks.findByIdAndRoomId(offer.getTaskId(), roomId).isPresent())
                .map(offer -> Map.of("taskId", String.valueOf(offer.getTaskId()),
                        "memberId", String.valueOf(offer.getMemberId())))
                .orElse(Map.of());
    }
}
