/*
 * 할 일 외부 API(A056 보드, A057 직접 추가, A058 상세, A065 변경 근거). 권한은 모두 MEMBER다.
 *
 * 누가 부르나: 모바일 PWA.
 * 무엇을 부르나: CurrentMemberPort로 요청자가 방 구성원인지 먼저 확인한 뒤 task 서비스를 부른다.
 * 오류 응답은 BApiExceptionHandler가 만든다.
 */
package com.teamplemate.task.controller;

import com.teamplemate.shared.port.CurrentMemberPort;
import com.teamplemate.task.dto.TaskEventPage;
import com.teamplemate.task.dto.TaskInput;
import com.teamplemate.task.dto.TaskPage;
import com.teamplemate.task.dto.TaskResponse;
import com.teamplemate.task.entity.TaskStatus;
import com.teamplemate.task.service.TaskCreationService;
import com.teamplemate.task.service.TaskQueryService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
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

    public TaskController(CurrentMemberPort currentMember, TaskCreationService creation, TaskQueryService queries) {
        this.currentMember = currentMember;
        this.creation = creation;
        this.queries = queries;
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
}
