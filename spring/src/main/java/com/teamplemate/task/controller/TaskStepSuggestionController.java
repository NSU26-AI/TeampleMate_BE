/*
 * A060 할 일 세부 단계 제안 API. 권한은 MEMBER다.
 * 주소가 /tasks 아래가 아니라서 TaskController와 따로 둔다.
 *
 * 누가 부르나: 모바일 PWA(할 일 직접 추가 화면). 사람이 제안을 확인한 뒤 A056·A061로 저장한다.
 * 무엇을 부르나: CurrentMemberPort로 방 구성원인지 확인한 뒤 StepSuggestionService를 부른다.
 * 오류 응답은 BApiExceptionHandler가 만든다. 저장하지 않으므로 Idempotency-Key는 받지 않는다.
 */
package com.teamplemate.task.controller;

import com.teamplemate.shared.port.CurrentMemberPort;
import com.teamplemate.task.dto.StepSuggestionRequest;
import com.teamplemate.task.dto.StepSuggestionResponse;
import com.teamplemate.task.service.StepSuggestionService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class TaskStepSuggestionController {

    private final CurrentMemberPort currentMember;
    private final StepSuggestionService suggestions;

    public TaskStepSuggestionController(CurrentMemberPort currentMember, StepSuggestionService suggestions) {
        this.currentMember = currentMember;
        this.suggestions = suggestions;
    }

    /** A060. 비멤버는 403(CurrentMemberPort 계약)이고 AI를 부르지 않는다. */
    @PostMapping("/api/v1/rooms/{roomId}/task-step-suggestions")
    public StepSuggestionResponse suggest(@PathVariable long roomId,
            @RequestBody @Valid StepSuggestionRequest request) {
        currentMember.require(roomId);
        return new StepSuggestionResponse(
                suggestions.suggest(roomId, request.title(), request.description()));
    }
}
