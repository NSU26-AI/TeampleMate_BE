/*
 * 담당 제안·응답·순위 유스케이스(F-10, 설계 §5 제안·응답, A063·A064).
 *
 * 누가 부르나: TaskController(A063 제안 이력, A064 수락·거절), TaskCreationService(직접 지정·자원자 제안),
 *              내부 도구 API(TaskToolController: A094 순위, A101 에이전트 제안).
 * 무엇을 부르나: task 도메인의 저장소, AssigneeCandidatePort(후보 정보, A 도메인),
 *               AssignmentScorePolicy(점수·순위), WorkloadService(기간 몫 업무량), TaskEventRecorder, RoomClockPort(방 기준 시각).
 *
 * 동시성: 제안을 만들거나 응답하는 트랜잭션은 가장 먼저 업무 행을 잠근다(SELECT ... FOR UPDATE, ERD 4절).
 * 같은 업무의 요청은 줄을 서므로, 잠근 뒤에 읽은 제안 상태는 트랜잭션이 끝날 때까지 다른 요청이 바꾸지 못한다.
 * 요청자가 방 구성원인지는 호출자가 먼저 확인한다.
 */
package com.teamplemate.task.service;

import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.task.dto.AssignmentOfferResponse;
import com.teamplemate.task.entity.AssignmentStatus;
import com.teamplemate.task.entity.ScoreSnapshot;
import com.teamplemate.task.entity.Task;
import com.teamplemate.task.entity.TaskAssignment;
import com.teamplemate.task.entity.TaskEventKind;
import com.teamplemate.task.entity.TaskStatus;
import com.teamplemate.task.port.AssigneeCandidatePort;
import com.teamplemate.task.port.AssigneeCandidatePort.AssigneeProfile;
import com.teamplemate.task.repository.TaskAssignmentRepository;
import com.teamplemate.task.repository.TaskRepository;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TaskAssignmentService {

    // 끝난 업무. 업무량에 넣지 않고 새 담당 제안도 받지 않는다
    private static final List<TaskStatus> CLOSED = List.of(TaskStatus.DONE, TaskStatus.CANCELLED);

    private final TaskRepository tasks;
    private final TaskAssignmentRepository assignments;
    private final AssigneeCandidatePort candidates;
    private final AssignmentScorePolicy scorePolicy;
    private final WorkloadService workloads;
    private final TaskEventRecorder recorder;
    private final RoomClockPort clock;
    // 거절 시 ASSIGNMENT_REJECTED 실행을 만든다(ReplyService가 runs를 쓰는 방식과 같다)
    private final AgentRunService runs;

    public TaskAssignmentService(TaskRepository tasks, TaskAssignmentRepository assignments,
            AssigneeCandidatePort candidates, AssignmentScorePolicy scorePolicy, WorkloadService workloads,
            TaskEventRecorder recorder, RoomClockPort clock, AgentRunService runs) {
        this.runs = runs;
        this.tasks = tasks;
        this.assignments = assignments;
        this.candidates = candidates;
        this.scorePolicy = scorePolicy;
        this.workloads = workloads;
        this.recorder = recorder;
        this.clock = clock;
    }

    /**
     * 이 업무를 맡길 후보를 순위대로 돌려준다(A094). 이 업무를 거절한 사람과 지금 수락한 담당자는 뺀다.
     * 회의 자원은 생성할 때 바로 제안하는 데만 쓰므로 여기서는 모두 volunteered=false다.
     *
     * @return 후보가 없으면 빈 목록
     * @throws ApiException 이 방에 없는 업무면 RESOURCE_NOT_FOUND
     */
    @Transactional(readOnly = true)
    public List<AssignmentScorePolicy.Ranked> rank(long roomId, long taskId) {
        Task task = tasks.findByIdAndRoomId(taskId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        return ranked(task);
    }

    /**
     * 에이전트가 고른 후보에게 제안한다(A101). 서버가 순위를 다시 계산해 1위만 받는다.
     * 거절했던 사람은 순위에 없으므로 함께 거절된다.
     *
     * 이미 수락한 담당자가 있는 업무는 누구에게도 제안하지 않는다. 담당 교체는 재배분 투표의 HANDOVER 결과로만
     * 시작해야 한다(PRD F-11, ERD 4절). 여기서 받으면 투표 없이 AI 판단만으로 담당이 바뀔 수 있다.
     *
     * @param reason 후보에게 보여 줄 제안 이유. 점수는 에이전트에게서 받지 않고 코드가 계산한다(CLAUDE.md 7절)
     * @throws ApiException 이 방에 없는 업무면 RESOURCE_NOT_FOUND.
     *                      끝난 업무, 열린 제안이 있음, 담당자가 있음, 1위가 아니면 INVALID_STATE
     */
    @Transactional
    public AssignmentOfferResponse proposeByAgent(long roomId, long taskId, long memberId, String reason) {
        Task task = lockForProposal(roomId, taskId);
        // 업무 행을 잠근 뒤에 확인하므로, 확인하고 저장하는 사이에 다른 요청이 수락할 수 없다
        if (task.getCurrentAssignmentId() != null) {
            throw new ApiException(ErrorCode.INVALID_STATE, "담당자가 있는 할 일은 재배분 투표로만 넘길 수 있습니다.");
        }
        AssignmentScorePolicy.Ranked top = ranked(task).stream()
                .findFirst()
                .filter(first -> first.memberId() == memberId)
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_STATE, "1순위 담당 후보가 아닙니다."));
        return save(task, top, reason, false);
    }

    /**
     * 순위와 관계없이 지정한 사람에게 제안한다(직접 지정, 회의 자원자).
     *
     * proposeByAgent와 달리 담당자가 있는 업무도 받는다. 재배분 투표에서 HANDOVER가 채택되면 다음 작업의
     * 결과 적용이 이 메서드로 새 후보에게 제안하며, 수락 전까지는 기존 담당자를 유지한다(ERD 4절).
     * 그래서 담당자 유무 검사를 lockForProposal에 두지 않는다.
     *
     * @param volunteered 회의에서 자원한 후보인지
     * @throws ApiException 이 방에 없는 업무면 RESOURCE_NOT_FOUND.
     *                      끝난 업무, 열린 제안이 있음, 이미 담당자이거나 방의 후보가 아니면 INVALID_STATE
     */
    @Transactional
    public AssignmentOfferResponse proposeDirect(long roomId, long taskId, long memberId, String reason,
            boolean volunteered) {
        Task task = lockForProposal(roomId, taskId);
        if (Objects.equals(currentAssigneeId(task), memberId)) {
            throw new ApiException(ErrorCode.INVALID_STATE, "이미 이 할 일의 담당자입니다.");
        }
        AssignmentScorePolicy.Ranked candidate = score(task, Set.of()).stream()
                .filter(ranked -> ranked.memberId() == memberId)
                .findFirst()
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_STATE, "이 방의 담당 후보가 아닙니다."));
        return save(task, candidate, reason, volunteered);
    }

    /**
     * 담당 후보 포트(A 도메인)를 지금 쓸 수 있는지 미리 확인한다. 회의록 확정이 자원자 제안을 만들기 전에 부른다.
     *
     * 왜 필요한가: createFromMinutes와 proposeToVolunteer는 @Transactional(REQUIRED)이라, 안에서 포트가 던진
     * 예외를 바깥에서 catch해도 트랜잭션이 rollback-only가 되어 확정 전체가 취소된다. 그래서 그 호출 전에 여기서 먼저 확인한다.
     * 이 메서드는 일부러 @Transactional이 아니다: 여기서 난 예외가 호출자 트랜잭션을 rollback-only로 만들지 않는다.
     *
     * @return 포트가 DEPENDENCY_UNAVAILABLE을 던지면 false(운영에서 A 어댑터가 아직 없을 때), 아니면 true
     */
    public boolean isCandidateSourceAvailable(long roomId) {
        try {
            candidates.findActiveProfiles(roomId, clock.roomNow(roomId));
            return true;
        } catch (ApiException e) {
            if (e.code() == ErrorCode.DEPENDENCY_UNAVAILABLE) {
                return false;
            }
            throw e;
        }
    }

    /**
     * 회의에서 자원한 사람에게 제안한다. 그 사이 방을 나갔으면 아무것도 하지 않는다(업무는 남는다).
     * proposeDirect의 예외를 잡아 넘기면 트랜잭션이 롤백 전용이 되므로, 구성원 여부를 먼저 확인한다.
     */
    @Transactional
    public void proposeToVolunteer(long roomId, long taskId, long memberId, String reason) {
        Task task = lockForProposal(roomId, taskId);
        score(task, Set.of()).stream()
                .filter(ranked -> ranked.memberId() == memberId)
                .findFirst()
                .ifPresent(candidate -> save(task, candidate, reason, true));
    }

    /**
     * 제안 대상이 수락하거나 거절한다(A064). 거절은 제안 행에만 남기고 다음 후보에게 자동으로 제안하지 않는다.
     * 수락하면 기존 담당은 SUPERSEDED가 되고 업무가 새 제안을 가리킨다.
     *
     * @param actorMemberId 응답하는 팀원
     * @param reason        거절 사유. 없으면 null. 수락이면 저장하지 않는다
     * @throws ApiException 이 방·업무의 제안이 아니면 RESOURCE_NOT_FOUND, 제안 대상이 아니면 FORBIDDEN,
     *                      이미 응답했거나, 완료·취소된 업무를 수락하면 INVALID_STATE(거절은 할 수 있다)
     */
    @Transactional
    public AssignmentOfferResponse respond(long roomId, long taskId, long offerId, long actorMemberId,
            boolean accept, String reason) {
        // 반드시 잠금이 첫 조회다. 제안을 먼저 읽으면 잠금을 기다리는 동안 바뀐 상태를 못 본다
        Task task = lock(roomId, taskId);
        TaskAssignment offer = assignments.findById(offerId)
                .filter(found -> found.getTaskId() == taskId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (offer.getMemberId() != actorMemberId) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        if (offer.getStatus() != AssignmentStatus.PROPOSED) {
            throw new ApiException(ErrorCode.INVALID_STATE, "이미 응답한 제안입니다.");
        }

        Instant at = clock.roomNow(roomId);
        if (accept) {
            accept(task, offer, at);
        } else {
            offer.reject(reason, at);
            // 같은 트랜잭션에서 실행을 만든다. 롤백되면 거절과 실행이 함께 사라진다. 같은 제안 ID는 start가 멱등 처리한다
            runs.start(roomId, TriggerType.ASSIGNMENT_REJECTED, String.valueOf(offerId));
        }
        return AssignmentOfferResponse.of(offer);
    }

    /**
     * 업무의 제안 이력(A063, 오래된 순).
     *
     * @throws ApiException 이 방에 없는 업무면 RESOURCE_NOT_FOUND
     */
    @Transactional(readOnly = true)
    public List<AssignmentOfferResponse> offers(long roomId, long taskId) {
        tasks.findByIdAndRoomId(taskId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        return assignments.findByTaskIdOrderById(taskId).stream().map(AssignmentOfferResponse::of).toList();
    }

    // 담당 교체까지 포함한 수락 처리. 업무 행을 잠근 상태에서만 부른다
    private void accept(Task task, TaskAssignment offer, Instant at) {
        // 기존 담당을 끝내기 전에 먼저 확인한다
        task.requireAssignable();
        Long previousMemberId = null;
        if (task.getCurrentAssignmentId() != null) {
            TaskAssignment previous = assignments.findById(task.getCurrentAssignmentId()).orElseThrow();
            previous.supersede(at);
            previousMemberId = previous.getMemberId();
            // 기존 행의 UPDATE를 먼저 보낸다. 순서가 바뀌면 "업무당 수락 1개" 부분 유니크 인덱스에 걸린다
            assignments.flush();
        }
        offer.accept(at);
        task.assign(offer.getId());

        // 이력에는 당시의 담당·마감과 변경 전후를 남긴다(ERD 4절)
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("previousAssigneeMemberId", previousMemberId);
        payload.put("assigneeMemberId", offer.getMemberId());
        payload.put("dueAt", task.getDueAt().toString());
        recorder.record(task.getId(), offer.getMemberId(),
                previousMemberId == null ? TaskEventKind.ASSIGNED : TaskEventKind.HANDED_OVER, payload, at);
    }

    private Task lock(long roomId, long taskId) {
        return tasks.findForUpdate(taskId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    // 새 제안을 만들 수 있는 업무를 잠그고 돌려준다. 잠근 뒤에 확인해야 열린 제안이 두 개 생기지 않는다
    private Task lockForProposal(long roomId, long taskId) {
        Task task = lock(roomId, taskId);
        if (CLOSED.contains(task.getStatus())) {
            throw new ApiException(ErrorCode.INVALID_STATE, "끝난 할 일에는 담당을 제안할 수 없습니다.");
        }
        if (assignments.existsByTaskIdAndStatus(taskId, AssignmentStatus.PROPOSED)) {
            throw new ApiException(ErrorCode.INVALID_STATE, "응답을 기다리는 제안이 이미 있습니다.");
        }
        return task;
    }

    private AssignmentOfferResponse save(Task task, AssignmentScorePolicy.Ranked candidate, String reason,
            boolean volunteered) {
        ScoreSnapshot snapshot = new ScoreSnapshot(candidate.score(), candidate.ruleVersion(),
                candidate.skillMatch(), candidate.availableMinutes(), candidate.assignedMinutes());
        // ID가 IDENTITY라 save하는 순간 INSERT가 나간다. 같은 트랜잭션의 앞선 변경을 먼저 보낸다
        assignments.flush();
        TaskAssignment offer = assignments.save(TaskAssignment.propose(task.getId(), candidate.memberId(), reason,
                snapshot, volunteered, clock.roomNow(task.getRoomId())));
        return AssignmentOfferResponse.of(offer);
    }

    /**
     * 이 팀원이 방의 활성 멤버인지 확인한다. 답장 BLOCKED에서 도움을 요청할 상대를 검사할 때 쓴다(A100).
     * 활성 멤버 목록은 담당 후보 포트(AssigneeCandidatePort)가 알려 준다. 그 계약이 가용 시간의
     * 끝 시각을 받으므로 순위 계산과 같은 창(windowEnd)을 넘긴다.
     *
     * @throws ApiException 이 방에 없는 업무면 RESOURCE_NOT_FOUND
     */
    @Transactional(readOnly = true)
    public boolean isActiveMember(long roomId, long taskId, long memberId) {
        Task task = tasks.findByIdAndRoomId(taskId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        return candidates.findActiveProfiles(roomId, windowEnd(task, clock.roomNow(roomId))).stream()
                .anyMatch(profile -> profile.memberId() == memberId);
    }

    // 거절한 사람과 현재 담당자를 뺀 순위
    private List<AssignmentScorePolicy.Ranked> ranked(Task task) {
        Set<Long> excluded = assignments.findByTaskIdOrderById(task.getId()).stream()
                .filter(offer -> offer.getStatus() == AssignmentStatus.REJECTED
                        || offer.getStatus() == AssignmentStatus.ACCEPTED)
                .map(TaskAssignment::getMemberId)
                .collect(Collectors.toSet());
        return score(task, excluded);
    }

    // 후보의 가용 시간과 업무량을 셀 마지막 시각: 할 일 마감(설계 §5).
    // 마감이 이미 지났으면 셀 기간이 비어 버리므로 지금부터 7일로 한다
    private Instant windowEnd(Task task, Instant now) {
        return task.getDueAt().isAfter(now) ? task.getDueAt() : now.plus(WorkloadPolicy.DEFAULT_WINDOW);
    }

    // 후보 정보에 현재 업무량을 합쳐 점수 정책에 넘긴다. 가용 시간과 업무량은 같은 until까지 센다
    private List<AssignmentScorePolicy.Ranked> score(Task task, Set<Long> excludedMemberIds) {
        Instant now = clock.roomNow(task.getRoomId());
        Instant until = windowEnd(task, now);
        List<AssigneeProfile> profiles = candidates.findActiveProfiles(task.getRoomId(), until);
        Map<Long, Integer> workload = workloads.assignedMinutes(task.getRoomId(), now, until);
        List<AssignmentScorePolicy.Candidate> inputs = profiles.stream()
                .map(profile -> new AssignmentScorePolicy.Candidate(profile.memberId(), profile.skills(),
                        profile.availableMinutes(),
                        workload.getOrDefault(profile.memberId(), 0),
                        profile.examWeek(), false))
                .toList();
        return scorePolicy.rank(Set.copyOf(task.getRequiredSkills()), inputs, excludedMemberIds);
    }

    // 담당자가 없으면 null
    private Long currentAssigneeId(Task task) {
        Long assignmentId = task.getCurrentAssignmentId();
        return assignmentId == null
                ? null
                : assignments.findById(assignmentId).map(TaskAssignment::getMemberId).orElse(null);
    }
}
