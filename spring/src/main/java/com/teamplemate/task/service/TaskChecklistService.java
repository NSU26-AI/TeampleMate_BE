/*
 * 체크리스트 유스케이스(F-10, A061 구성 수정, A062 단계 완료·취소, 설계 §5)와 답장 DONE의 전체 완료(A100).
 *
 * 누가 부르나: TaskController, conversation의 DoneReplyEffect(completeAll).
 * 무엇을 부르나: TaskEditGuard(잠금·권한·version), TaskStepRepository, TaskProgressPolicy(상태 계산),
 *               TaskEventRecorder, RoomClockPort, TaskQueryService(응답 만들기).
 * 상태는 요청에서 받지 않고 항상 단계 수로 계산한다(CLAUDE.md 7절). 단계만 바뀌어도 업무 version은 1 오른다.
 */
package com.teamplemate.task.service;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.CurrentMemberPort.CurrentMember;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.task.dto.StepTexts;
import com.teamplemate.task.dto.TaskResponse;
import com.teamplemate.task.entity.Task;
import com.teamplemate.task.entity.TaskEventKind;
import com.teamplemate.task.entity.TaskStatus;
import com.teamplemate.task.entity.TaskStep;
import com.teamplemate.task.repository.TaskRepository;
import com.teamplemate.task.repository.TaskStepRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TaskChecklistService {

    private final TaskEditGuard guard;
    private final TaskRepository tasks;
    private final TaskStepRepository steps;
    private final TaskProgressPolicy progressPolicy;
    private final TaskEventRecorder recorder;
    private final TaskQueryService queries;
    private final RoomClockPort clock;

    public TaskChecklistService(TaskEditGuard guard, TaskRepository tasks, TaskStepRepository steps,
            TaskProgressPolicy progressPolicy, TaskEventRecorder recorder, TaskQueryService queries,
            RoomClockPort clock) {
        this.guard = guard;
        this.tasks = tasks;
        this.steps = steps;
        this.progressPolicy = progressPolicy;
        this.recorder = recorder;
        this.queries = queries;
        this.clock = clock;
    }

    /**
     * 체크리스트를 요청한 구성으로 바꾼다(A061). id가 있는 단계는 유지하고, 없는 것은 새로 만들고,
     * 빠진 것은 지운다. 완료한 단계의 문구를 바꾸면 완료를 해제한다(확인한 내용이 달라졌기 때문).
     * 구성이 그대로면 version과 이력을 늘리지 않는다.
     *
     * @return 바꾼 뒤의 업무
     * @throws ApiException 같은 id가 두 번 오면 VALIDATION_ERROR, 이 업무의 단계가 아닌 id면
     *                      RESOURCE_NOT_FOUND, 나머지는 TaskEditGuard와 같다
     */
    @Transactional
    public TaskResponse replace(long roomId, long taskId, CurrentMember actor, StepTexts request) {
        Task task = guard.lockForEdit(roomId, taskId, actor, request.version());
        apply(task, request.steps(), actor.memberId());
        return queries.get(roomId, taskId);
    }

    /**
     * 잠근 업무의 체크리스트를 wanted 구성으로 바꾼다. 권한과 version은 부르는 쪽이 확인한다.
     * A061(replace)과 재배분 투표의 범위 줄이기(ReassignResultHandler)가 함께 쓴다.
     *
     * @param actorMemberId 바꾼 팀원. 투표 결과처럼 사람이 아니면 null
     */
    void apply(Task task, List<StepTexts.Step> wantedSteps, Long actorMemberId) {
        long roomId = task.getRoomId();
        long taskId = task.getId();
        List<TaskStep> current = stepsOf(taskId);
        Map<Long, TaskStep> byId = current.stream().collect(Collectors.toMap(TaskStep::getId, Function.identity()));

        // 아무것도 바꾸기 전에 id부터 확인한다
        Set<Long> keptIds = new HashSet<>();
        for (StepTexts.Step wanted : wantedSteps) {
            if (wanted.id() != null && !keptIds.add(Long.valueOf(wanted.id()))) {
                throw new ApiException(ErrorCode.VALIDATION_ERROR, "같은 단계가 두 번 있습니다.");
            }
        }
        if (!byId.keySet().containsAll(keptIds)) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }

        // 이력에는 바꾸기 전 구성을 남겨야 하므로 엔티티를 고치기 전에 옮겨 적는다
        List<Map<String, Object>> before = snapshot(current);
        List<TaskStep> result = new ArrayList<>();
        for (int position = 0; position < wantedSteps.size(); position++) {
            StepTexts.Step wanted = wantedSteps.get(position);
            if (wanted.id() == null) {
                result.add(steps.save(TaskStep.create(taskId, wanted.text(), position)));
                continue;
            }
            TaskStep step = byId.get(Long.valueOf(wanted.id()));
            if (!step.getText().equals(wanted.text())) {
                step.rename(wanted.text());
                step.uncheck();
            }
            step.moveTo(position);
            result.add(step);
        }
        steps.deleteAll(current.stream().filter(step -> !keptIds.contains(step.getId())).toList());

        List<Map<String, Object>> after = snapshot(result);
        if (!before.equals(after)) {
            // 순서만 바뀐 경우에도 before/after의 배열 순서가 달라 여기로 온다
            Instant at = clock.roomNow(roomId);
            TaskStatus previous = applyProgress(task, result, at);
            recorder.record(taskId, actorMemberId, TaskEventKind.EDITED,
                    Map.of("before", before, "after", after), at);
            recordTransition(task, previous, actorMemberId, at);
            tasks.flush();
        }
    }

    /**
     * 단계 하나를 완료하거나 취소한다(A062). 이미 요청한 상태면 처음 확인한 사람과 시각을 그대로 두고,
     * version과 이력도 늘리지 않는다(기여 리포트의 근거가 덮이지 않게).
     *
     * @return 바꾼 뒤의 업무
     * @throws ApiException 이 업무의 단계가 아니면 RESOURCE_NOT_FOUND, 나머지는 TaskEditGuard와 같다
     */
    @Transactional
    public TaskResponse check(long roomId, long taskId, long stepId, CurrentMember actor, int version,
            boolean completed) {
        Task task = guard.lockForEdit(roomId, taskId, actor, version);
        List<TaskStep> current = stepsOf(taskId);
        TaskStep step = current.stream()
                .filter(found -> found.getId() == stepId)
                .findFirst()
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));

        if ((step.getCompletedAt() != null) != completed) {
            // 완료 시각은 데모 시간 이동(F-17)을 따르는 방 시각이다
            Instant at = clock.roomNow(roomId);
            if (completed) {
                step.check(actor.memberId(), at);
            } else {
                step.uncheck();
            }
            TaskStatus previous = applyProgress(task, current, at);
            recorder.record(taskId, actor.memberId(),
                    completed ? TaskEventKind.STEP_CHECKED : TaskEventKind.STEP_UNCHECKED,
                    Map.of("stepId", String.valueOf(stepId), "text", step.getText()), at);
            recordTransition(task, previous, actor.memberId(), at);
            tasks.flush();
        }
        return queries.get(roomId, taskId);
    }

    /**
     * 담당자가 "다 했어요"라고 답했을 때 남은 단계를 모두 완료한다(A100 DONE, API 명세 A071).
     * 화면에서 고치는 것이 아니라서 version은 받지 않는다. 대신 업무 행을 잠근다.
     * 이미 확인한 단계는 처음 확인한 사람과 시각을 그대로 둔다(기여 리포트의 근거).
     * 남은 단계가 없으면 아무것도 바꾸지 않는다.
     *
     * @param memberId 답장한 팀원. 이 업무의 현재 담당자여야 한다
     * @return 바꾼 뒤의 업무
     * @throws ApiException 이 방에 없는 업무면 RESOURCE_NOT_FOUND, 담당자가 아니거나 취소된 업무면 INVALID_STATE
     */
    @Transactional
    public TaskResponse completeAll(long roomId, long taskId, long memberId) {
        Task task = guard.lockForAssignee(roomId, taskId, memberId);
        List<TaskStep> current = stepsOf(taskId);
        List<TaskStep> remaining = current.stream().filter(step -> step.getCompletedAt() == null).toList();
        if (!remaining.isEmpty()) {
            Instant at = clock.roomNow(roomId);
            remaining.forEach(step -> step.check(memberId, at));
            TaskStatus previous = applyProgress(task, current, at);
            for (TaskStep step : remaining) {
                recorder.record(taskId, memberId, TaskEventKind.STEP_CHECKED,
                        Map.of("stepId", String.valueOf(step.getId()), "text", step.getText()), at);
            }
            recordTransition(task, previous, memberId, at);
            tasks.flush();
        }
        return queries.get(roomId, taskId);
    }

    private List<TaskStep> stepsOf(long taskId) {
        return steps.findByTaskIdInOrderByPositionAscIdAsc(List.of(taskId));
    }

    // 단계로 상태를 다시 계산해 반영하고 바꾸기 전 상태를 돌려준다. 이력 저장(flush)보다 먼저 불러야 한다
    private TaskStatus applyProgress(Task task, List<TaskStep> taskSteps, Instant at) {
        TaskStatus previous = task.getStatus();
        int completed = (int) taskSteps.stream().filter(step -> step.getCompletedAt() != null).count();
        task.applyProgress(progressPolicy.status(completed, taskSteps.size()));
        // 상태가 그대로여도 업무 version은 올라가야 한다
        task.touch(at);
        return previous;
    }

    // DONE에 들어가면 COMPLETED, DONE에서 나오면 REOPENED를 남긴다
    private void recordTransition(Task task, TaskStatus previous, Long actorMemberId, Instant at) {
        TaskStatus now = task.getStatus();
        if ((previous == TaskStatus.DONE) == (now == TaskStatus.DONE)) {
            return;
        }
        recorder.record(task.getId(), actorMemberId,
                now == TaskStatus.DONE ? TaskEventKind.COMPLETED : TaskEventKind.REOPENED,
                Map.of("before", previous.name(), "after", now.name()), at);
    }

    // 이력용 사본. 완료가 해제되거나 지워지는 단계의 확인자를 남긴다
    private static List<Map<String, Object>> snapshot(List<TaskStep> taskSteps) {
        return taskSteps.stream().map(step -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", String.valueOf(step.getId()));
            item.put("text", step.getText());
            item.put("completedByMemberId",
                    step.getCompletedByMemberId() == null ? null : String.valueOf(step.getCompletedByMemberId()));
            return item;
        }).toList();
    }
}
