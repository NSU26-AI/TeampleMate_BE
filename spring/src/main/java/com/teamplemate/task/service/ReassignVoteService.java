/*
 * 재배분 투표를 여는 유스케이스(F-11, API 명세 A102 create_reassign_vote).
 *
 * 누가 부르나: TaskToolController(AI 도구). 팀 공개 실행인지와 호출 한도는 컨트롤러 쪽에서 먼저 확인한다.
 * 무엇을 부르나: task 저장소, TaskAssignmentService(활성 멤버 확인), ReassignVotePort(투표 엔진, A 도메인),
 *               ReassignVoteAnnouncementPort(팀 대화 알림), RoomClockPort(방 기준 시각).
 *
 * 순서: 할 일을 잠근다 → 상태와 선택지를 모두 검증한다 → 투표를 연다 → 팀 대화에 알린다.
 * 검증이 하나라도 틀리면 투표와 메시지를 만들지 않는다. 알림이 실패하면 트랜잭션 전체가 롤백된다.
 * 거절 코드: 보낸 값이 틀리면 400 VALIDATION_ERROR, 할 일의 상태가 맞지 않으면 409 INVALID_STATE.
 */
package com.teamplemate.task.service;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.OpenedVote;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.task.dto.ReassignVoteRequest;
import com.teamplemate.shared.dto.VoteResponse;
import com.teamplemate.task.entity.Task;
import com.teamplemate.task.entity.TaskAssignment;
import com.teamplemate.task.entity.TaskStatus;
import com.teamplemate.task.entity.TaskStep;
import com.teamplemate.task.port.ReassignVoteAnnouncementPort;
import com.teamplemate.task.port.ReassignVotePort;
import com.teamplemate.task.repository.TaskAssignmentRepository;
import com.teamplemate.task.repository.TaskRepository;
import com.teamplemate.task.repository.TaskStepRepository;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReassignVoteService {

    private final TaskRepository tasks;
    private final TaskAssignmentRepository assignments;
    private final TaskStepRepository steps;
    private final TaskAssignmentService assignmentService;
    private final ReassignVotePort votes;
    private final ReassignVoteAnnouncementPort announcements;
    private final RoomClockPort clock;

    public ReassignVoteService(TaskRepository tasks, TaskAssignmentRepository assignments,
            TaskStepRepository steps, TaskAssignmentService assignmentService, ReassignVotePort votes,
            ReassignVoteAnnouncementPort announcements, RoomClockPort clock) {
        this.tasks = tasks;
        this.assignments = assignments;
        this.steps = steps;
        this.assignmentService = assignmentService;
        this.votes = votes;
        this.announcements = announcements;
        this.clock = clock;
    }

    /**
     * 선택지를 검증하고 재배분 투표를 연다.
     *
     * @param runId 투표를 여는 에이전트 실행 ID. 팀 대화 메시지에 남긴다
     * @return 방금 연 투표
     * @throws ApiException 이 방에 없는 업무면 RESOURCE_NOT_FOUND, 끝났거나 비활성이거나 담당자가 없으면
     *                      INVALID_STATE, 마감·선택지 값이 틀리면 VALIDATION_ERROR,
     *                      투표 엔진에 연결할 수 없으면 DEPENDENCY_UNAVAILABLE
     */
    @Transactional
    public VoteResponse create(long roomId, long runId, ReassignVoteRequest.Vote request) {
        long taskId = Long.parseLong(request.taskId());
        // 잠금이 첫 조회다. 검증과 투표 생성 사이에 담당 수락이 끼어들지 못하게 한다
        Task task = tasks.findForUpdate(taskId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        long assigneeId = requireReassignable(task);

        Instant now = clock.roomNow(roomId);
        Instant closesAt = request.closesAt().toInstant();
        if (!closesAt.isAfter(now)) {
            throw invalid("투표 마감은 지금보다 뒤여야 합니다.");
        }
        ReassignVotePort.Options options = options(request.options());
        for (ReassignVotePort.Option option : options.values()) {
            // 새 동작이 생기면 컴파일러가 검증을 빠뜨리지 않게 알려 준다
            switch (option.action()) {
                case POSTPONE -> requireLaterDue(task, option.newDueAt(), now);
                case HANDOVER -> requireOtherMember(task, assigneeId, option.targetMemberId());
                case REDUCE_SCOPE -> requireOwnSteps(task, option.remainingStepIds());
            }
        }

        OpenedVote vote = votes.open(roomId, taskId, closesAt, options);
        String title = "‘" + task.getTitle() + "’ 재배분";
        announcements.announce(roomId, runId, vote.voteId(), title + " 투표를 열었습니다.");
        return VoteResponse.opened(roomId, "REASSIGN", title, vote);
    }

    // 재배분할 수 있는 업무인지 확인하고 현재 담당자의 ID를 돌려준다
    private long requireReassignable(Task task) {
        if (!task.isActive() || task.getStatus() == TaskStatus.DONE || task.getStatus() == TaskStatus.CANCELLED) {
            throw new ApiException(ErrorCode.INVALID_STATE, "진행 중인 할 일만 재배분할 수 있습니다.");
        }
        if (task.getCurrentAssignmentId() == null) {
            throw new ApiException(ErrorCode.INVALID_STATE, "담당자가 없는 할 일은 재배분할 수 없습니다.");
        }
        TaskAssignment current = assignments.findById(task.getCurrentAssignmentId()).orElseThrow();
        return current.getMemberId();
    }

    // 요청의 선택지를 포트 형식으로 바꾼다. 조합 규칙은 record 생성자가 검사하므로 그 예외를 400으로 바꾼다.
    // Action.valueOf도 모르는 값(ADOPT_RULE 등)에 IllegalArgumentException을 던진다
    private ReassignVotePort.Options options(List<ReassignVoteRequest.Option> inputs) {
        try {
            return new ReassignVotePort.Options(inputs.stream()
                    .map(input -> new ReassignVotePort.Option(input.label(),
                            ReassignVotePort.Action.valueOf(input.action()),
                            toInstant(input.newDueAt()),
                            input.targetMemberId() == null ? null : Long.valueOf(input.targetMemberId()),
                            toIds(input.remainingStepIds()),
                            input.newStepTexts()))
                    .toList());
        } catch (IllegalArgumentException e) {
            throw invalid("선택지는 마감 연기, 담당 변경, 범위 축소를 하나씩 담고 동작에 맞는 값만 넣어야 합니다.");
        }
    }

    private void requireLaterDue(Task task, Instant newDueAt, Instant now) {
        // 마감이 이미 지난 할 일은 지금 마감보다 뒤여도 과거일 수 있다
        if (!newDueAt.isAfter(now)) {
            throw invalid("새 마감은 지금보다 뒤여야 합니다.");
        }
        if (!newDueAt.isAfter(task.getDueAt())) {
            throw invalid("새 마감은 지금 마감보다 뒤여야 합니다.");
        }
    }

    private void requireOtherMember(Task task, long assigneeId, long targetMemberId) {
        if (targetMemberId == assigneeId
                || !assignmentService.isActiveMember(task.getRoomId(), task.getId(), targetMemberId)) {
            throw invalid("넘겨받을 사람은 현재 담당자가 아닌 이 방의 팀원이어야 합니다.");
        }
    }

    // 남길 단계는 모두 이 할 일의 것이어야 한다. 다른 업무의 단계 ID가 투표에 실리면 안 된다
    private void requireOwnSteps(Task task, List<Long> remainingStepIds) {
        Set<Long> own = steps.findByTaskIdInOrderByPositionAscIdAsc(List.of(task.getId())).stream()
                .map(TaskStep::getId)
                .collect(Collectors.toSet());
        if (!own.containsAll(remainingStepIds)) {
            throw invalid("남길 단계는 이 할 일의 체크리스트여야 합니다.");
        }
    }

    private static Instant toInstant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    private static List<Long> toIds(List<String> values) {
        return values == null ? null : values.stream().map(Long::valueOf).toList();
    }

    private static ApiException invalid(String message) {
        return new ApiException(ErrorCode.VALIDATION_ERROR, message);
    }
}
