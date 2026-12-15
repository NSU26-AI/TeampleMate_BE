/*
 * 재배분 투표 결과를 할 일에 적용한다(F-11, ERD 4절 투표).
 *
 * 누가 부르나: vote 도메인의 VoteApplier. 적용과 투표의 APPLIED 전이가 한 트랜잭션이다.
 * 무엇을 부르나: task 저장소, TaskAssignmentService(넘기기), TaskChecklistService(범위 줄이기), TaskEventRecorder.
 *
 * 투표 중에 상황이 바뀌어 적용할 수 없으면 ApiException을 던지고, 투표는 CANCELLED가 된다.
 */
package com.teamplemate.task.service;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.task.dto.StepTexts;
import com.teamplemate.task.entity.Task;
import com.teamplemate.task.entity.TaskEventKind;
import com.teamplemate.task.entity.TaskStatus;
import com.teamplemate.task.entity.TaskStep;
import com.teamplemate.task.repository.TaskRepository;
import com.teamplemate.task.repository.TaskStepRepository;
import com.teamplemate.vote.entity.VoteKind;
import com.teamplemate.vote.service.VoteOutcome;
import com.teamplemate.vote.service.VoteResultHandler;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class ReassignResultHandler implements VoteResultHandler {

    // 새 담당 제안에 남기는 이유. 투표 결과라는 사실만 적는다
    private static final String HANDOVER_REASON = "재배분 투표 결과에 따라 제안합니다.";

    private final TaskRepository tasks;
    private final TaskStepRepository steps;
    private final TaskAssignmentService assignments;
    private final TaskChecklistService checklists;
    private final TaskEventRecorder recorder;
    private final RoomClockPort clock;

    public ReassignResultHandler(TaskRepository tasks, TaskStepRepository steps, TaskAssignmentService assignments,
            TaskChecklistService checklists, TaskEventRecorder recorder, RoomClockPort clock) {
        this.tasks = tasks;
        this.steps = steps;
        this.assignments = assignments;
        this.checklists = checklists;
        this.recorder = recorder;
        this.clock = clock;
    }

    @Override
    public VoteKind kind() {
        return VoteKind.REASSIGN;
    }

    @Override
    @Transactional
    public void apply(VoteOutcome outcome) {
        Task task = tasks.findForUpdate(outcome.taskId(), outcome.roomId())
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!task.isActive() || task.getStatus() == TaskStatus.DONE || task.getStatus() == TaskStatus.CANCELLED) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        Map<String, Object> parameters = outcome.parameters();
        switch (outcome.action()) {
            case "POSTPONE" -> postpone(task, Instant.parse((String) parameters.get("newDueAt")));
            // 제안만 만든다. 수락하기 전까지 기존 담당자를 해제하지 않는다
            case "HANDOVER" -> assignments.proposeDirect(outcome.roomId(), task.getId(),
                    number(parameters.get("targetMemberId")), HANDOVER_REASON, false);
            case "REDUCE_SCOPE" -> reduce(task, ids(parameters.get("remainingStepIds")),
                    (List<?>) parameters.get("newStepTexts"));
            default -> throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
    }

    private void postpone(Task task, Instant newDueAt) {
        Instant previous = task.getDueAt();
        Instant at = clock.roomNow(task.getRoomId());
        // 투표 중에 마감이 더 뒤로 바뀌었으면 앞당기지 않고, 새 마감이 이미 지났으면 넣지 않는다
        if (!newDueAt.isAfter(previous) || !newDueAt.isAfter(at)) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        task.edit(task.getTitle(), task.getDescription(), task.getRequiredSkills(), task.getEstimatedMinutes(),
                newDueAt);
        task.touch(at);
        recorder.record(task.getId(), null, TaskEventKind.DUE_CHANGED,
                Map.of("before", previous.toString(), "after", newDueAt.toString()), at);
    }

    // 남길 단계는 지금 순서를 유지하고, 새 단계를 뒤에 붙인다
    private void reduce(Task task, Set<Long> remaining, List<?> newTexts) {
        List<TaskStep> current = steps.findByTaskIdInOrderByPositionAscIdAsc(List.of(task.getId()));
        List<StepTexts.Step> wanted = new ArrayList<>(current.stream()
                .filter(step -> remaining.contains(step.getId()))
                .map(step -> new StepTexts.Step(String.valueOf(step.getId()), step.getText()))
                .toList());
        // 투표 중에 남길 단계가 지워졌으면 뜻이 달라지므로 적용하지 않는다
        if (wanted.size() != remaining.size()) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        newTexts.forEach(text -> wanted.add(new StepTexts.Step(null, (String) text)));
        checklists.apply(task, wanted, null);
    }

    // jsonb에서 읽은 숫자는 크기에 따라 Integer나 Long이다
    private static long number(Object value) {
        return ((Number) value).longValue();
    }

    private static Set<Long> ids(Object value) {
        return ((List<?>) value).stream().map(ReassignResultHandler::number).collect(Collectors.toSet());
    }
}
