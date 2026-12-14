/*
 * 내 1:1 대화 외부 API(A072 조회, A073 고충·메시지 접수). 권한은 SELF_MEMBER.
 *
 * 누가 부르나: 모바일 PWA.
 * 무엇을 부르나: CurrentMemberPort로 방 구성원인지 먼저 확인한 뒤 conversation의 MessageQueryService,
 *               ComplaintIntakeService.
 * 대화의 주인은 인증에서만 정한다. 다른 팀원을 고르는 파라미터나 본문 필드는 받지 않는다.
 */
package com.teamplemate.complaint.controller;

import com.teamplemate.complaint.service.ComplaintIntakeService;
import com.teamplemate.conversation.dto.MessageInput;
import com.teamplemate.conversation.dto.MessagePage;
import com.teamplemate.conversation.dto.MessageResponse;
import com.teamplemate.conversation.service.MessageQueryService;
import com.teamplemate.shared.port.CurrentMemberPort;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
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
@RequestMapping("/api/v1/rooms/{roomId}/private-messages/me")
public class PrivateMessageController {

    private final CurrentMemberPort currentMember;
    private final MessageQueryService queries;
    private final ComplaintIntakeService intake;

    public PrivateMessageController(CurrentMemberPort currentMember, MessageQueryService queries,
            ComplaintIntakeService intake) {
        this.currentMember = currentMember;
        this.queries = queries;
        this.intake = intake;
    }

    /** A072. */
    @GetMapping
    public MessagePage list(@PathVariable long roomId,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        long actor = currentMember.require(roomId).memberId();
        return queries.privatePage(roomId, actor, cursor, limit);
    }

    /** A073. Idempotency-Key는 필수지만 아직 저장하지 않아 같은 요청을 다시 보내면 고충이 또 생긴다(#23). */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public MessageResponse send(@PathVariable long roomId,
            @RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid MessageInput input) {
        long actor = currentMember.require(roomId).memberId();
        Long replyToId = input.replyToMessageId() == null ? null : Long.valueOf(input.replyToMessageId());
        return intake.receive(roomId, actor, input.text(), replyToId);
    }
}
