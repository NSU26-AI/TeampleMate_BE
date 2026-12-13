/*
 * 할 일 내부 도구 API(A092 get_task_detail, A094 rank_assignees, A101 propose_assignee). 권한은 AGENT_SERVICE.
 *
 * 누가 부르나: AI 서버(ai/app/tools/client.py). 서비스 토큰은 InternalServiceTokenFilter가 먼저 확인한다.
 * 무엇을 부르나: task 서비스. 에이전트는 방 구성원이 아니므로 CurrentMemberPort를 쓰지 않고 roomId는 본문에서 받는다.
 *              다른 방의 업무는 서비스가 404로 숨긴다.
 *
 * Idempotency-Key는 필수지만 아직 저장하지 않는다(#23). 쓰기인 A101은 "열린 제안 1개" 규칙이 중복 효과를 막아
 * 같은 요청을 다시 보내면 409 INVALID_STATE가 된다.
 */
package com.teamplemate.task.controller;

import com.teamplemate.task.dto.AssignmentOfferResponse;
import com.teamplemate.task.dto.ProposeAssigneeRequest;
import com.teamplemate.task.dto.RankedAssigneeResponse;
import com.teamplemate.task.dto.TaskResponse;
import com.teamplemate.task.dto.TaskToolRequest;
import com.teamplemate.task.service.TaskAssignmentService;
import com.teamplemate.task.service.TaskQueryService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/v1/tools")
public class TaskToolController {

    private final TaskQueryService queries;
    private final TaskAssignmentService assignments;

    public TaskToolController(TaskQueryService queries, TaskAssignmentService assignments) {
        this.queries = queries;
        this.assignments = assignments;
    }

    /** A092. */
    @PostMapping("/get_task_detail")
    public TaskResponse getTaskDetail(@RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid TaskToolRequest request) {
        return queries.get(Long.parseLong(request.roomId()), Long.parseLong(request.taskId()));
    }

    /** A094. */
    @PostMapping("/rank_assignees")
    public List<RankedAssigneeResponse> rankAssignees(
            @RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid TaskToolRequest request) {
        return assignments.rank(Long.parseLong(request.roomId()), Long.parseLong(request.taskId())).stream()
                .map(RankedAssigneeResponse::of)
                .toList();
    }

    /**
     * A101. 여기서 업무를 먼저 읽지 않는다. 서비스 트랜잭션의 첫 조회가 업무 행 잠금이어야
     * 동시에 온 제안이 둘 다 통과하지 않는다.
     */
    @PostMapping("/propose_assignee")
    public AssignmentOfferResponse proposeAssignee(
            @RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid ProposeAssigneeRequest request) {
        return assignments.proposeByAgent(Long.parseLong(request.roomId()), Long.parseLong(request.taskId()),
                Long.parseLong(request.memberId()), request.reason());
    }
}
