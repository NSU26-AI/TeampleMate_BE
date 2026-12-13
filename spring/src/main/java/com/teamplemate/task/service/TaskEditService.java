/*
 * 할 일 내용 수정 유스케이스(A059, 설계 §5 체크리스트·수정).
 *
 * 누가 부르나: TaskController.
 * 무엇을 부르나: TaskEditGuard(잠금·권한·version), 평가 연결 저장소, TaskEventRecorder, RoomClockPort,
 *               TaskQueryService(응답 만들기).
 * 상태(status)는 여기서 바꾸지 않는다. 단계 체크(TaskChecklistService)로만 정해지며, 완료한 업무도 내용은 고칠 수 있다.
 */
package com.teamplemate.task.service;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.CurrentMemberPort.CurrentMember;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.task.dto.TaskPatch;
import com.teamplemate.task.dto.TaskResponse;
import com.teamplemate.task.entity.Task;
import com.teamplemate.task.entity.TaskEventKind;
import com.teamplemate.task.entity.TaskRubricLink;
import com.teamplemate.task.repository.TaskRepository;
import com.teamplemate.task.repository.TaskRubricLinkRepository;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TaskEditService {

    private final TaskEditGuard guard;
    private final TaskRepository tasks;
    private final TaskRubricLinkRepository rubricLinks;
    private final TaskEventRecorder recorder;
    private final TaskQueryService queries;
    private final RoomClockPort clock;

    public TaskEditService(TaskEditGuard guard, TaskRepository tasks, TaskRubricLinkRepository rubricLinks,
            TaskEventRecorder recorder, TaskQueryService queries, RoomClockPort clock) {
        this.guard = guard;
        this.tasks = tasks;
        this.rubricLinks = rubricLinks;
        this.recorder = recorder;
        this.queries = queries;
        this.clock = clock;
    }

    /**
     * 보낸 항목만 바꾼다. 실제로 달라진 것이 없으면 version과 이력을 늘리지 않는다.
     * 마감 변경은 DUE_CHANGED, 그 밖의 내용·평가 연결 변경은 EDITED로 남기고 둘 다면 두 건이다.
     *
     * @return 바꾼 뒤의 업무
     * @throws ApiException 바꿀 항목이 하나도 없으면 VALIDATION_ERROR, 나머지는 TaskEditGuard와 같다
     */
    @Transactional
    public TaskResponse patch(long roomId, long taskId, CurrentMember actor, TaskPatch request) {
        if (request.hasNoChange()) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "바꿀 항목이 하나 이상 있어야 합니다.");
        }
        Task task = guard.lockForEdit(roomId, taskId, actor, request.version());

        // 이력의 payload는 바뀐 항목만 before/after에 같은 이름으로 담는다
        Map<String, Object> before = new LinkedHashMap<>();
        Map<String, Object> after = new LinkedHashMap<>();
        String title = changed("title", task.getTitle(), request.title(), before, after);
        String description = changed("description", task.getDescription(), request.description(), before, after);
        List<String> skills = changed("requiredSkills", task.getRequiredSkills(), request.requiredSkills(),
                before, after);
        int minutes = changed("estimatedMinutes", task.getEstimatedMinutes(), request.estimatedMinutes(),
                before, after);
        // DB(timestamptz)는 마이크로초까지만 저장하므로 같은 정밀도로 맞춰야 "변화 없음"을 알 수 있다
        Instant dueAt = request.dueAt() == null
                ? task.getDueAt()
                : request.dueAt().toInstant().truncatedTo(ChronoUnit.MICROS);
        Instant previousDueAt = task.getDueAt();
        boolean dueChanged = !dueAt.equals(previousDueAt);
        replaceRubricLinks(taskId, request.rubricItemIds(), before, after);

        boolean edited = !after.isEmpty();
        if (edited || dueChanged) {
            Instant at = clock.roomNow(roomId);
            task.edit(title, description, skills, minutes, dueAt);
            // 평가 연결만 바뀌어도 version이 올라가야 한다
            task.touch(at);
            // 이력 저장이 영속성 컨텍스트를 flush하므로, 업무 변경을 모두 끝낸 뒤에 남겨야 version이 1만 오른다
            if (dueChanged) {
                recorder.record(taskId, actor.memberId(), TaskEventKind.DUE_CHANGED,
                        Map.of("before", previousDueAt.toString(), "after", dueAt.toString()), at);
            }
            if (edited) {
                recorder.record(taskId, actor.memberId(), TaskEventKind.EDITED,
                        Map.of("before", before, "after", after), at);
            }
            // 응답의 version이 DB와 같도록 변경을 먼저 보낸다
            tasks.flush();
        }
        return queries.get(roomId, taskId);
    }

    // 평가 연결은 전부 지우고 다시 넣지 않는다. UNIQUE(task_id, rubric_item_id)에 걸리지 않게 차이만 반영한다
    private void replaceRubricLinks(long taskId, List<String> requested, Map<String, Object> before,
            Map<String, Object> after) {
        if (requested == null) {
            return;
        }
        Set<Long> wanted = requested.stream().map(Long::valueOf)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        List<TaskRubricLink> links = rubricLinks.findByTaskIdInOrderById(List.of(taskId));
        Set<Long> current = links.stream().map(TaskRubricLink::getRubricItemId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (current.equals(wanted)) {
            return;
        }
        rubricLinks.deleteAll(links.stream().filter(link -> !wanted.contains(link.getRubricItemId())).toList());
        wanted.stream()
                .filter(id -> !current.contains(id))
                .forEach(id -> rubricLinks.save(TaskRubricLink.of(taskId, id)));
        before.put("rubricItemIds", current.stream().map(String::valueOf).toList());
        after.put("rubricItemIds", wanted.stream().map(String::valueOf).toList());
    }

    // 요청 값(null이면 보내지 않음)이 지금 값과 다르면 전후를 기록한다. 반환값은 저장할 값이다
    private static <T> T changed(String field, T current, T requested, Map<String, Object> before,
            Map<String, Object> after) {
        if (requested == null || Objects.equals(current, requested)) {
            return current;
        }
        before.put(field, current);
        after.put(field, requested);
        return requested;
    }
}
