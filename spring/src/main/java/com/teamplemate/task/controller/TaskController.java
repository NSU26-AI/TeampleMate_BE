/*
 * 할 일 외부 API(A056 보드, A057 직접 추가, A058 상세, A059 수정, A061 체크리스트 구성, A062 단계 완료·취소,
 * A065 변경 근거, A063 담당 제안 이력, A064 제안 수락·거절).
 * 권한은 MEMBER이고, A064는 제안 대상 본인(OFFER_TARGET), A059·A061·A062는 담당자 또는 방장(ASSIGNEE/OWNER)이다.
 *
 * 누가 부르나: 모바일 PWA.
 * 무엇을 부르나: CurrentMemberPort로 요청자가 방 구성원인지 먼저 확인한 뒤 task 서비스를 부른다.
 * 오류 응답은 BApiExceptionHandler가 만든다.
 */
package com.teamplemate.task.controller;

import com.teamplemate.shared.port.CurrentMemberPort;
import com.teamplemate.task.dto.AssignmentOfferResponse;
import com.teamplemate.task.dto.OfferResponseRequest;
import com.teamplemate.task.dto.StepCheck;
import com.teamplemate.task.dto.StepTexts;
import com.teamplemate.task.dto.TaskEventPage;
import com.teamplemate.task.dto.TaskInput;
import com.teamplemate.task.dto.TaskPage;
import com.teamplemate.task.dto.TaskPatch;
import com.teamplemate.task.dto.TaskResponse;
import com.teamplemate.task.entity.TaskStatus;
import com.teamplemate.task.service.TaskAssignmentService;
import com.teamplemate.task.service.TaskChecklistService;
import com.teamplemate.task.service.TaskCreationService;
import com.teamplemate.task.service.TaskEditService;
import com.teamplemate.task.service.TaskQueryService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/tasks")
public class TaskController {

    private final CurrentMemberPort currentMember;
    private final TaskCreationService creation;
    private final TaskQueryService queries;
    private final TaskAssignmentService assignments;

    private final TaskEditService edits;
    private final TaskChecklistService checklists;

    public TaskController(CurrentMemberPort currentMember, TaskCreationService creation, TaskQueryService queries,
            TaskAssignmentService assignments, TaskEditService edits, TaskChecklistService checklists) {
        this.currentMember = currentMember;
        this.creation = creation;
        this.queries = queries;
        this.assignments = assignments;
        this.edits = edits;
        this.checklists = checklists;
    }

    /** A056. 조건 값이 정의에 없으면 400이다. */
    @GetMapping
    public TaskPage list(@PathVariable long roomId,
            @RequestParam(required = false) TaskStatus status,
            @RequestParam(required = false) @Positive Long assigneeMemberId,
            @RequestParam(required = false) Boolean overdue,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        currentMember.require(roomId);
        return queries.page(roomId,
                new TaskQueryService.TaskFilter(status, assigneeMemberId, overdue, cursor, limit));
    }

    /**
     * A057. Idempotency-Key는 필수지만 아직 저장하지 않으므로 같은 요청을 다시 보내면 업무가 또 생긴다(#23).
     * 생성 트랜잭션이 끝난 뒤 따로 조회해서, 저장된 version 등이 응답에 그대로 담긴다.
     */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public TaskResponse create(@PathVariable long roomId,
            @RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid TaskInput input) {
        long actor = currentMember.require(roomId).memberId();
        long taskId = creation.createManual(roomId, actor, input.toCommand());
        return queries.get(roomId, taskId);
    }

    /** A058. */
    @GetMapping("/{taskId}")
    public TaskResponse get(@PathVariable long roomId, @PathVariable long taskId) {
        currentMember.require(roomId);
        return queries.get(roomId, taskId);
    }

    /** A065. */
    @GetMapping("/{taskId}/events")
    public TaskEventPage events(@PathVariable long roomId, @PathVariable long taskId,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        currentMember.require(roomId);
        return queries.events(roomId, taskId, cursor, limit);
    }

    /** A059. 담당자 또는 방장인지는 서비스가 확인한다(A061, A062도 같다). */
    @PatchMapping("/{taskId}")
    public TaskResponse patch(@PathVariable long roomId, @PathVariable long taskId,
            @RequestBody @Valid TaskPatch request) {
        return edits.patch(roomId, taskId, currentMember.require(roomId), request);
    }

    /** A061. 체크리스트 전체 교체. */
    @PutMapping("/{taskId}/steps")
    public TaskResponse replaceSteps(@PathVariable long roomId, @PathVariable long taskId,
            @RequestBody @Valid StepTexts request) {
        return checklists.replace(roomId, taskId, currentMember.require(roomId), request);
    }

    /** A062. */
    @PutMapping("/{taskId}/steps/{stepId}/completion")
    public TaskResponse checkStep(@PathVariable long roomId, @PathVariable long taskId, @PathVariable long stepId,
            @RequestBody @Valid StepCheck request) {
        return checklists.check(roomId, taskId, stepId, currentMember.require(roomId), request.version(),
                request.completed());
    }

    /** A063. */
    @GetMapping("/{taskId}/assignment-offers")
    public List<AssignmentOfferResponse> offers(@PathVariable long roomId, @PathVariable long taskId) {
        currentMember.require(roomId);
        return assignments.offers(roomId, taskId);
    }

    /** A064. 제안 대상 본인인지는 서비스가 확인한다. Idempotency-Key는 받기만 한다(#23). */
    @PostMapping("/{taskId}/assignment-offers/{offerId}/response")
    public AssignmentOfferResponse respond(@PathVariable long roomId, @PathVariable long taskId,
            @PathVariable long offerId,
            @RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid OfferResponseRequest request) {
        long actor = currentMember.require(roomId).memberId();
        return assignments.respond(roomId, taskId, offerId, actor, request.accept(), request.reason());
    }
}
