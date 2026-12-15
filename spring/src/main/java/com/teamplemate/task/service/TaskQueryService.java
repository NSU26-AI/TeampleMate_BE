/*
 * 할 일 조회 유스케이스(A056 목록, A058 상세, A065 변경 근거, 열린 업무 조회).
 *
 * 누가 부르나: TaskController, 위험도·업무량을 계산하는 유스케이스(openTasks).
 * 무엇을 부르나: task 도메인의 저장소, TaskProgressPolicy(진행률·지연), RoomClockPort(방 기준 시각).
 * 진행률, 지연, 담당자는 저장된 값을 그대로 믿지 않고 조회할 때 코드가 정한다(CLAUDE.md 7절).
 * 요청자가 방 구성원인지는 호출자가 먼저 확인한다. 여기서는 roomId가 일치하는 업무만 보여 준다.
 */
package com.teamplemate.task.service;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.task.dto.TaskEventPage;
import com.teamplemate.task.dto.TaskEventResponse;
import com.teamplemate.task.dto.TaskPage;
import com.teamplemate.task.dto.TaskResponse;
import com.teamplemate.task.dto.TaskStepResponse;
import com.teamplemate.task.entity.Task;
import com.teamplemate.task.entity.TaskAssignment;
import com.teamplemate.task.entity.TaskEvent;
import com.teamplemate.task.entity.TaskRubricLink;
import com.teamplemate.task.entity.TaskSource;
import com.teamplemate.task.entity.TaskStatus;
import com.teamplemate.task.entity.TaskStep;
import com.teamplemate.task.repository.TaskAssignmentRepository;
import com.teamplemate.task.repository.TaskEventRepository;
import com.teamplemate.task.repository.TaskRepository;
import com.teamplemate.task.repository.TaskRubricLinkRepository;
import com.teamplemate.task.repository.TaskStepRepository;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TaskQueryService {

    // 목록 크기(openapi limit: 기본 20, 1~100)
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;

    // 끝난 업무. 지연으로 보지 않고 열린 업무에서도 뺀다
    private static final List<TaskStatus> CLOSED = List.of(TaskStatus.DONE, TaskStatus.CANCELLED);

    private final TaskRepository tasks;
    private final TaskStepRepository steps;
    private final TaskAssignmentRepository assignments;
    private final TaskRubricLinkRepository rubricLinks;
    private final TaskEventRepository events;
    private final TaskProgressPolicy progressPolicy;
    private final RoomClockPort clock;

    public TaskQueryService(TaskRepository tasks, TaskStepRepository steps, TaskAssignmentRepository assignments,
            TaskRubricLinkRepository rubricLinks, TaskEventRepository events, TaskProgressPolicy progressPolicy,
            RoomClockPort clock) {
        this.tasks = tasks;
        this.steps = steps;
        this.assignments = assignments;
        this.rubricLinks = rubricLinks;
        this.events = events;
        this.progressPolicy = progressPolicy;
        this.clock = clock;
    }

    /**
     * 목록 조건(A056). 모두 선택 항목이라 null이면 거르지 않는다.
     *
     * @param cursor 이전 응답의 nextCursor
     * @param limit  null이면 20
     */
    public record TaskFilter(TaskStatus status, Long assigneeMemberId, Boolean overdue, String cursor,
            Integer limit) {
    }

    /**
     * 끝나지 않은 업무의 요약.
     *
     * @param assigneeMemberId 담당자가 없으면 null
     * @param milestoneId      연결한 단계가 없으면 null
     * @param estimatedMinutes 할 일 전체의 추정 시간(분). 업무량 계산에 쓴다
     */
    public record OpenTask(long taskId, Long assigneeMemberId, Instant dueAt, int progressPercent,
            Long milestoneId, int estimatedMinutes) {
    }

    /** 다른 도메인이 활성 미완료 업무의 제목을 확인할 때 쓰는 요약. */
    public record OpenTaskSummary(long taskId, String title) {
    }

    /**
     * 업무 상세.
     *
     * @throws ApiException 이 방에 없는 업무면 RESOURCE_NOT_FOUND
     */
    @Transactional(readOnly = true)
    public TaskResponse get(long roomId, long taskId) {
        return responses(roomId, List.of(find(roomId, taskId))).get(0);
    }

    /**
     * 활성 업무 목록(최신순). 계획 초안(is_active=false)은 숨긴다.
     *
     * @throws ApiException cursor나 limit이 잘못되면 VALIDATION_ERROR
     */
    @Transactional(readOnly = true)
    public TaskPage page(long roomId, TaskFilter filter) {
        int limit = limit(filter.limit());
        Long before = cursor(filter.cursor());
        Instant now = clock.roomNow(roomId);

        // Specification: 있는 조건만 골라 WHERE 절을 코드로 조립하는 Spring Data의 방식
        Specification<Task> spec = (root, query, cb) -> {
            List<Predicate> where = new ArrayList<>();
            where.add(cb.equal(root.get("roomId"), roomId));
            where.add(cb.isTrue(root.get("active")));
            if (before != null) {
                where.add(cb.lessThan(root.get("id"), before));
            }
            if (filter.status() != null) {
                where.add(cb.equal(root.get("status"), filter.status()));
            }
            if (filter.assigneeMemberId() != null) {
                // 담당자는 업무가 가리키는 수락한 제안(current_assignment_id)의 팀원이다
                Subquery<Long> current = query.subquery(Long.class);
                Root<TaskAssignment> assignment = current.from(TaskAssignment.class);
                current.select(assignment.get("id"))
                        .where(cb.equal(assignment.get("memberId"), filter.assigneeMemberId()));
                where.add(root.get("currentAssignmentId").in(current));
            }
            if (filter.overdue() != null) {
                // TaskProgressPolicy.isOverdue와 같은 조건을 DB에서 거른다(cursor 페이지 크기를 맞추기 위해)
                Predicate overdue = cb.and(
                        cb.not(root.get("status").in(CLOSED)),
                        cb.lessThan(root.<Instant>get("dueAt"), now));
                where.add(filter.overdue() ? overdue : cb.not(overdue));
            }
            return cb.and(where.toArray(Predicate[]::new));
        };

        // 다음 페이지가 있는지 알려고 1건을 더 읽는다
        List<Task> found = tasks.findBy(spec,
                query -> query.sortBy(Sort.by(Sort.Direction.DESC, "id")).limit(limit + 1).all());
        List<Task> pageTasks = found.subList(0, Math.min(limit, found.size()));
        String nextCursor = found.size() > limit ? String.valueOf(pageTasks.get(limit - 1).getId()) : null;
        return new TaskPage(responses(roomId, pageTasks), nextCursor);
    }

    /**
     * 업무의 변경 근거(최신순).
     *
     * @throws ApiException 이 방에 없는 업무면 RESOURCE_NOT_FOUND, cursor나 limit이 잘못되면 VALIDATION_ERROR
     */
    @Transactional(readOnly = true)
    public TaskEventPage events(long roomId, long taskId, String cursor, Integer limit) {
        find(roomId, taskId);
        int size = limit(limit);
        Long before = cursor(cursor);
        List<TaskEvent> found = events.findByTaskIdAndIdLessThanOrderByIdDesc(taskId,
                before == null ? Long.MAX_VALUE : before, Limit.of(size + 1));
        List<TaskEvent> pageEvents = found.subList(0, Math.min(size, found.size()));
        String nextCursor = found.size() > size ? String.valueOf(pageEvents.get(size - 1).getId()) : null;
        List<TaskEventResponse> items = pageEvents.stream()
                .map(event -> TaskEventResponse.of(event, summary(event)))
                .toList();
        return new TaskEventPage(items, nextCursor);
    }

    /** 이 방의 활성 업무 중 DONE·CANCELLED가 아닌 것(ID 순). */
    @Transactional(readOnly = true)
    public List<OpenTask> openTasks(long roomId) {
        List<Task> open = tasks.findByRoomIdAndActiveTrueAndStatusNotInOrderById(roomId, CLOSED);
        Map<Long, List<TaskStep>> stepsByTask = stepsByTask(open);
        Map<Long, Long> assignees = assigneesByAssignment(open);
        return open.stream()
                .map(task -> new OpenTask(task.getId(), assigneeOf(task, assignees), task.getDueAt(),
                        progress(stepsByTask.getOrDefault(task.getId(), List.of())), task.getMilestoneId(),
                        task.getEstimatedMinutes()))
                .toList();
    }

    /** 이 방의 활성 미완료 업무 요약. 다른 도메인은 task 저장소 대신 이 조회를 호출한다. */
    @Transactional(readOnly = true)
    public List<OpenTaskSummary> openTaskSummaries(long roomId) {
        return tasks.findByRoomIdAndActiveTrueAndStatusNotInOrderById(roomId, CLOSED).stream()
                .map(task -> new OpenTaskSummary(task.getId(), task.getTitle()))
                .toList();
    }

    /** 이 방의 활성 업무 중 끝나지 않았고 마감이 now보다 앞선 것의 수. 지연 판정은 목록(A056)과 같은 정책을 쓴다. */
    @Transactional(readOnly = true)
    public int countOverdue(long roomId, Instant now) {
        // openTasks가 DONE·CANCELLED를 이미 뺐으므로 "끝났는지"는 false다
        return (int) openTasks(roomId).stream()
                .filter(task -> progressPolicy.isOverdue(false, task.dueAt(), now))
                .count();
    }

    private Task find(long roomId, long taskId) {
        return tasks.findByIdAndRoomId(taskId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    // 업무 여러 건을 응답으로 바꾼다. 단계·담당·평가 연결은 업무마다 읽지 않고 한 번에 모아 읽는다
    private List<TaskResponse> responses(long roomId, List<Task> found) {
        Instant now = clock.roomNow(roomId);
        Map<Long, List<TaskStep>> stepsByTask = stepsByTask(found);
        Map<Long, Long> assignees = assigneesByAssignment(found);
        Map<Long, List<Long>> rubrics = rubricLinks.findByTaskIdInOrderById(ids(found)).stream()
                .collect(Collectors.groupingBy(TaskRubricLink::getTaskId,
                        Collectors.mapping(TaskRubricLink::getRubricItemId, Collectors.toList())));
        return found.stream().map(task -> {
            List<TaskStep> taskSteps = stepsByTask.getOrDefault(task.getId(), List.of());
            boolean overdue = progressPolicy.isOverdue(CLOSED.contains(task.getStatus()), task.getDueAt(), now);
            return TaskResponse.of(task, assigneeOf(task, assignees), overdue, progress(taskSteps),
                    taskSteps.stream().map(TaskStepResponse::of).toList(),
                    rubrics.getOrDefault(task.getId(), List.of()));
        }).toList();
    }

    private Map<Long, List<TaskStep>> stepsByTask(List<Task> found) {
        return steps.findByTaskIdInOrderByPositionAscIdAsc(ids(found)).stream()
                .collect(Collectors.groupingBy(TaskStep::getTaskId));
    }

    // 키는 담당 제안 ID, 값은 팀원 ID
    private Map<Long, Long> assigneesByAssignment(List<Task> found) {
        List<Long> assignmentIds = found.stream().map(Task::getCurrentAssignmentId).filter(Objects::nonNull).toList();
        return assignments.findAllById(assignmentIds).stream()
                .collect(Collectors.toMap(TaskAssignment::getId, TaskAssignment::getMemberId));
    }

    private static Long assigneeOf(Task task, Map<Long, Long> assignees) {
        Long assignmentId = task.getCurrentAssignmentId();
        return assignmentId == null ? null : assignees.get(assignmentId);
    }

    private static List<Long> ids(List<Task> found) {
        return found.stream().map(Task::getId).toList();
    }

    private int progress(List<TaskStep> taskSteps) {
        int completed = (int) taskSteps.stream().filter(step -> step.getCompletedAt() != null).count();
        return progressPolicy.progressPercent(completed, taskSteps.size());
    }

    // 이력 문장은 코드가 만든다(설계 §5). 팀원 이름은 넣지 않고 actorMemberId로만 알린다
    private static String summary(TaskEvent event) {
        return switch (event.getKind()) {
            case CREATED -> TaskSource.MEETING.name().equals(event.getPayload().get("source"))
                    ? "회의록에서 할 일을 만들었습니다."
                    : "할 일을 추가했습니다.";
            case ASSIGNED -> "담당자가 정해졌습니다.";
            case STEP_CHECKED -> "완료 단계를 체크했습니다.";
            case STEP_UNCHECKED -> "완료 단계의 체크를 해제했습니다.";
            case COMPLETED -> "할 일을 완료했습니다.";
            case REOPENED -> "할 일을 다시 열었습니다.";
            case DUE_CHANGED -> "마감을 변경했습니다.";
            case HANDED_OVER -> "담당자가 바뀌었습니다.";
            case SCOPE_REDUCED -> "작업 범위를 줄였습니다.";
            case EDITED -> "할 일 내용을 수정했습니다.";
        };
    }

    private static int limit(Integer limit) {
        if (limit == null) {
            return DEFAULT_LIMIT;
        }
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "limit은 1~100이어야 합니다.");
        }
        return limit;
    }

    // cursor는 클라이언트에게는 뜻 없는 문자열이고, 안에는 마지막으로 보낸 항목의 ID가 들어 있다
    private static Long cursor(String cursor) {
        if (cursor == null) {
            return null;
        }
        try {
            return Long.valueOf(cursor);
        } catch (NumberFormatException e) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "cursor가 올바르지 않습니다.");
        }
    }
}
