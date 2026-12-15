/*
 * 할 일을 만드는 유스케이스(F-10, 설계 §5 생성).
 *
 * 누가 부르나: TaskController(A057 직접 추가), A 도메인의 회의록 확정 서비스(A051).
 * 무엇을 부르나: task 도메인의 저장소, TaskEventRecorder, RoomClockPort(방 기준 시각),
 *               TaskAssignmentService(직접 지정·자원자에게 담당 제안). 제안만으로는 담당자가 생기지 않는다,
 *               AgentRunService(회의록 확정 뒤 담당 제안을 맡길 MINUTES_READY 실행 생성).
 */
package com.teamplemate.task.service;

import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.task.entity.Task;
import com.teamplemate.task.entity.TaskEventKind;
import com.teamplemate.task.entity.TaskRubricLink;
import com.teamplemate.task.entity.TaskSource;
import com.teamplemate.task.entity.TaskStep;
import com.teamplemate.task.repository.TaskRepository;
import com.teamplemate.task.repository.TaskRubricLinkRepository;
import com.teamplemate.task.repository.TaskStepRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TaskCreationService {

    // 아래 길이는 마이그레이션의 컬럼 길이와 같아야 한다. 넘으면 DB 오류(500)가 나기 전에 400으로 답한다
    public static final int MAX_TITLE_LENGTH = 200;
    public static final int MAX_STEP_TEXT_LENGTH = 500;
    private static final int MAX_CANDIDATE_KEY_LENGTH = 100;

    // 코드가 만드는 담당 제안 이유(설계 §5)
    private static final String DIRECT_REASON = "직접 지정한 담당 제안";
    private static final String VOLUNTEER_REASON = "회의에서 자원";

    // 마이그레이션의 "작업 ID + 후보 키" UNIQUE 제약 이름
    private static final String ORIGIN_CONSTRAINT = "uq_tasks_origin";

    private final TaskRepository tasks;
    private final TaskStepRepository steps;
    private final TaskRubricLinkRepository rubricLinks;
    private final TaskEventRecorder recorder;
    private final TaskAssignmentService assignments;
    private final RoomClockPort clock;
    private final AgentRunService runs;

    public TaskCreationService(TaskRepository tasks, TaskStepRepository steps,
            TaskRubricLinkRepository rubricLinks, TaskEventRecorder recorder,
            TaskAssignmentService assignments, RoomClockPort clock, AgentRunService runs) {
        this.tasks = tasks;
        this.steps = steps;
        this.rubricLinks = rubricLinks;
        this.recorder = recorder;
        this.assignments = assignments;
        this.clock = clock;
        this.runs = runs;
    }

    /**
     * 만들 업무의 내용. HTTP(A057)와 회의록 경로가 모두 이 값을 거치므로 검증을 여기 한곳에 둔다.
     *
     * @param description       없으면 null
     * @param milestoneId       없으면 null
     * @param rubricItemIds     없으면 null 또는 빈 목록. 같은 ID가 겹치면 한 번만 연결한다
     * @param proposeToMemberId 직접 지정한 담당 후보. 없으면 null. 직접 추가(createManual)에서만 사용한다
     * @throws ApiException 제목·단계·스킬·추정 시간·마감이 규칙에 맞지 않으면 VALIDATION_ERROR
     */
    public record NewTaskCommand(String title, String description, Instant dueAt, Long milestoneId,
            List<String> requiredSkills, int estimatedMinutes, List<String> stepTexts, List<Long> rubricItemIds,
            Long proposeToMemberId) {

        public NewTaskCommand {
            require(hasLength(title, MAX_TITLE_LENGTH), "제목은 1~200자여야 합니다.");
            require(dueAt != null, "마감 시각이 필요합니다.");
            require(requiredSkills != null && requiredSkills.stream().allMatch(Objects::nonNull),
                    "필요한 스킬 목록이 필요합니다.");
            require(estimatedMinutes >= 1, "추정 시간은 1분 이상이어야 합니다.");
            require(stepTexts != null && !stepTexts.isEmpty()
                    && stepTexts.stream().allMatch(text -> hasLength(text, MAX_STEP_TEXT_LENGTH)),
                    "완료 단계는 1개 이상이고 각 문구는 1~500자여야 합니다.");
            require(rubricItemIds == null || rubricItemIds.stream().allMatch(Objects::nonNull),
                    "평가 항목 ID가 올바르지 않습니다.");
            rubricItemIds = rubricItemIds == null ? List.of() : rubricItemIds.stream().distinct().toList();
        }
    }

    /**
     * 회의록에서 사람이 확인한 업무 후보. A051이 만든다. 값 검증은 업무로 만들 때 NewTaskCommand가 한다.
     *
     * @param candidateKey      회의록 작업 안에서 후보를 구분하는 키(1~100자)
     * @param volunteerMemberId 회의에서 자원한 사람. 없으면 null. 업무를 새로 만들 때 바로 제안한다
     */
    public record MinutesCandidate(String candidateKey, String title, String description, Long volunteerMemberId,
            Instant dueAt, List<String> requiredSkills, int estimatedMinutes, List<String> stepTexts,
            List<Long> rubricItemIds) {
    }

    /** 후보를 새로 만들지 않고 기존 업무에 연결한다는 사람의 선택. */
    public record ExistingTaskLink(String candidateKey, long taskId) {
    }

    /**
     * 팀원이 직접 추가한 업무(source=MANUAL, 활성)를 만든다.
     *
     * @param actorMemberId 추가한 팀원. 호출자가 이 방의 구성원인지 확인한 뒤 넘긴다
     * @return 새 업무 ID
     * @throws ApiException 지정한 담당 후보가 이 방의 후보가 아니면 INVALID_STATE(업무도 만들지 않는다)
     */
    @Transactional
    public long createManual(long roomId, long actorMemberId, NewTaskCommand command) {
        long taskId = create(roomId, null, TaskSource.MANUAL, null, null, actorMemberId, command,
                clock.roomNow(roomId));
        if (command.proposeToMemberId() != null) {
            assignments.proposeDirect(roomId, taskId, command.proposeToMemberId(), DIRECT_REASON, false);
        }
        return taskId;
    }

    /**
     * 회의록 확정에서 확인한 후보를 업무(source=MEETING, 활성)로 만든다.
     * 같은 jobId + candidateKey로 다시 불러도 새로 만들지 않는다(ERD 4절 "작업 ID + 추출 후보 키").
     *
     * 만든 업무 중 담당 제안이 하나도 없는 것이 있으면 MINUTES_READY 실행을 같은 트랜잭션에서 만든다
     * (PRD 트리거 "회의 정리 후"). 키는 "회의ID:버전"이라 같은 버전을 다시 확정해도 실행은 늘지 않는다.
     * 담당 후보 점수는 여기서 계산하지 않고 에이전트 실행이 도구로 조회한다.
     *
     * @param minutesVersion 확정한 회의록 버전(1 이상)
     * @param accepted 사람이 확인한 후보
     * @param links    기존 업무에 연결한 후보. 여기 있는 후보는 만들지 않는다
     * @return 연결하지 않은 후보의 업무 ID(accepted 순서). 이미 만들어져 있던 것은 기존 ID
     * @throws ApiException 연결한 업무가 이 방에 없으면 RESOURCE_NOT_FOUND,
     *                      버전이 1보다 작거나 후보의 값이 규칙에 맞지 않거나 키가 겹치면 VALIDATION_ERROR,
     *                      같은 작업을 동시에 확정해 뒤처진 요청이면 INVALID_STATE. 어느 쪽이든 전부 취소된다
     */
    @Transactional
    public List<Long> createFromMinutes(long roomId, long meetingId, int minutesVersion, long jobId,
            long actorMemberId, List<MinutesCandidate> accepted, List<ExistingTaskLink> links) {
        require(minutesVersion >= 1, "회의록 버전은 1 이상이어야 합니다.");
        // 연결 대상부터 확인한다. 다른 방의 업무 ID는 존재 여부도 알려 주지 않는다(404)
        for (ExistingTaskLink link : links) {
            tasks.findByIdAndRoomId(link.taskId(), roomId)
                    .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        }
        Set<String> linkedKeys = links.stream().map(ExistingTaskLink::candidateKey).collect(Collectors.toSet());

        Instant at = clock.roomNow(roomId);
        Set<String> seenKeys = new HashSet<>();
        List<Long> ids = new ArrayList<>();
        for (MinutesCandidate candidate : accepted) {
            String key = candidate.candidateKey();
            require(hasLength(key, MAX_CANDIDATE_KEY_LENGTH) && seenKeys.add(key),
                    "후보 키는 1~100자이고 서로 달라야 합니다.");
            if (linkedKeys.contains(key)) {
                continue;
            }
            // 같은 작업을 다시 확정한 경우에는 먼저 만든 업무를 그대로 돌려준다
            Task existing = tasks.findByOriginJobIdAndOriginCandidateKey(jobId, key).orElse(null);
            if (existing != null) {
                if (existing.getRoomId() != roomId) {
                    throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
                }
                ids.add(existing.getId());
                continue;
            }
            NewTaskCommand command = new NewTaskCommand(candidate.title(), candidate.description(),
                    candidate.dueAt(), null, candidate.requiredSkills(), candidate.estimatedMinutes(),
                    candidate.stepTexts(), candidate.rubricItemIds(), null);
            long taskId = create(roomId, meetingId, TaskSource.MEETING, jobId, key, actorMemberId, command, at);
            if (candidate.volunteerMemberId() != null) {
                assignments.proposeToVolunteer(roomId, taskId, candidate.volunteerMemberId(), VOLUNTEER_REASON);
            }
            ids.add(taskId);
        }
        // 이번 확정의 업무 중 아직 제안하지 않은 것이 있을 때만 에이전트를 부른다. 전원이 자원했거나
        // 기존 업무 연결만 했으면 할 일이 없다. start는 같은 키의 실행이 있으면 새로 만들지 않는다
        if (tasks.findUnofferedByMeeting(roomId, meetingId).stream().anyMatch(task -> ids.contains(task.getId()))) {
            runs.start(roomId, TriggerType.MINUTES_READY, meetingId + ":" + minutesVersion);
        }
        return ids;
    }

    // 업무 한 건과 단계, 평가 항목 연결, CREATED 이력을 저장한다. 두 생성 경로가 함께 쓴다
    private long create(long roomId, Long meetingId, TaskSource source, Long originJobId, String originKey,
            long actorMemberId, NewTaskCommand command, Instant at) {
        // ID가 IDENTITY라 save하는 순간 INSERT가 나간다. 같은 트랜잭션의 앞선 변경을 먼저 보낸다
        tasks.flush();
        Task task = save(Task.create(roomId, meetingId, command.milestoneId(), command.title(),
                command.description(), command.requiredSkills(), command.estimatedMinutes(), command.dueAt(),
                source, true, originJobId, originKey));
        long taskId = task.getId();

        List<String> texts = command.stepTexts();
        for (int position = 0; position < texts.size(); position++) {
            steps.save(TaskStep.create(taskId, texts.get(position), position));
        }
        for (Long rubricItemId : command.rubricItemIds()) {
            rubricLinks.save(TaskRubricLink.of(taskId, rubricItemId));
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("source", source.name());
        payload.put("dueAt", command.dueAt().toString());
        recorder.record(taskId, actorMemberId, TaskEventKind.CREATED, payload, at);
        return taskId;
    }

    // 같은 작업을 두 요청이 동시에 확정하면 앞의 조회로는 막지 못하고 UNIQUE 제약에 걸린다. 500 대신 409로 알린다
    private Task save(Task task) {
        try {
            return tasks.save(task);
        } catch (DataIntegrityViolationException e) {
            if (e.getCause() instanceof ConstraintViolationException violation
                    && ORIGIN_CONSTRAINT.equals(violation.getConstraintName())) {
                throw new ApiException(ErrorCode.INVALID_STATE, "같은 회의록 작업을 이미 처리하고 있습니다.");
            }
            throw e;
        }
    }

    private static boolean hasLength(String value, int max) {
        return value != null && !value.isEmpty() && value.length() <= max;
    }

    private static void require(boolean valid, String message) {
        if (!valid) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, message);
        }
    }
}
