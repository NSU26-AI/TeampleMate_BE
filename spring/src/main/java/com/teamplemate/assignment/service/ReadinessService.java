package com.teamplemate.assignment.service;

import com.teamplemate.assignment.dto.ReadinessResponse;
import com.teamplemate.assignment.dto.ReadinessResponse.Item;
import com.teamplemate.assignment.dto.ReadinessResponse.Status;
import com.teamplemate.assignment.entity.Assignment;
import com.teamplemate.assignment.entity.AssignmentState;
import com.teamplemate.assignment.entity.RubricItem;
import com.teamplemate.assignment.port.TaskReadinessPort;
import com.teamplemate.assignment.repository.AssignmentRepository;
import com.teamplemate.assignment.repository.RubricItemRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.idempotency.IdempotentResponse;
import com.teamplemate.shared.port.CurrentMemberPort.CurrentMember;
import com.teamplemate.shared.port.RoomClockPort;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class ReadinessService {
    private final AssignmentRepository assignments;
    private final RubricItemRepository rubrics;
    private final TaskReadinessPort tasks;
    private final IdempotencyService idempotency;
    private final RoomClockPort clock;
    private final JsonMapper json;
    public ReadinessService(AssignmentRepository assignments, RubricItemRepository rubrics, TaskReadinessPort tasks,
            IdempotencyService idempotency, RoomClockPort clock, JsonMapper json) {
        this.assignments = assignments; this.rubrics = rubrics; this.tasks = tasks;
        this.idempotency = idempotency; this.clock = clock; this.json = json;
    }

    @Transactional
    public IdempotentResponse<ReadinessResponse> check(long roomId, CurrentMember actor, String key) {
        String scope = idempotency.scope("member:" + actor.memberId(), "POST", "/api/v1/rooms/" + roomId + "/readiness-checks");
        return idempotency.execute(scope, key, Map.of("roomId", roomId), ReadinessResponse.class,
                () -> new IdempotentResponse<>(200, calculate(roomId, true)));
    }

    @Transactional
    public ReadinessResponse latest(long roomId) {
        Assignment assignment = requiredAssignment(roomId);
        if (assignment.readinessResult() != null) return json.readValue(assignment.readinessResult(), ReadinessResponse.class);
        return calculate(roomId, true);
    }

    @Transactional(readOnly = true)
    public ReadinessResponse forAgent(long roomId) { return calculate(roomId, false); }

    private ReadinessResponse calculate(long roomId, boolean persist) {
        Assignment assignment = requiredAssignment(roomId);
        if (assignment.state() != AssignmentState.CONFIRMED) throw new ApiException(ErrorCode.RUBRIC_REQUIRED);
        List<RubricItem> items = rubrics.findByAssignmentIdOrderByPositionAscIdAsc(assignment.getId());
        if (items.isEmpty()) throw new ApiException(ErrorCode.RUBRIC_REQUIRED);
        var ids = items.stream().map(RubricItem::getId).toList();
        Map<Long, List<TaskReadinessPort.TaskLink>> byRubric = new HashMap<>();
        for (var link : tasks.linkedTasks(roomId, ids)) byRubric.computeIfAbsent(link.rubricItemId(), ignored -> new ArrayList<>()).add(link);
        List<Item> result = items.stream().map(item -> {
            var linked = byRubric.getOrDefault(item.getId(), List.of());
            int complete = (int) linked.stream().filter(TaskReadinessPort.TaskLink::completed).count();
            List<String> remaining = linked.stream().filter(task -> !task.completed())
                    .map(task -> Long.toString(task.taskId())).toList();
            Status status = linked.isEmpty() ? Status.EMPTY : complete == linked.size() ? Status.READY : Status.INSUFFICIENT;
            return new Item(Long.toString(item.getId()), item.title(), item.points(), status, complete, linked.size(), remaining);
        }).toList();
        int ready = (int) result.stream().filter(i -> i.status() == Status.READY).count();
        int empty = (int) result.stream().filter(i -> i.status() == Status.EMPTY).count();
        String summary = ready == result.size() ? "모든 평가 항목에 연결된 업무를 완료했습니다."
                : empty == result.size() ? "평가 항목에 연결된 업무가 없습니다."
                : "평가 항목별 연결 업무의 완료 상태를 확인해 주세요.";
        ReadinessResponse response = new ReadinessResponse(result, summary, clock.roomNow(roomId));
        if (persist) assignment.storeReadiness(json.writeValueAsString(response));
        return response;
    }

    private Assignment requiredAssignment(long roomId) {
        return assignments.findByRoomId(roomId).orElseThrow(() -> new ApiException(ErrorCode.RUBRIC_REQUIRED));
    }
}
