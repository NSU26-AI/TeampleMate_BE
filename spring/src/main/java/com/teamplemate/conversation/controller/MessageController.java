/*
 * 팀 대화 외부 API(A070 조회, A071 답장, A078 판단 기록). 권한은 MEMBER.
 *
 * 누가 부르나: 모바일 PWA.
 * 무엇을 부르나: CurrentMemberPort로 방 구성원인지 먼저 확인한 뒤 MessageQueryService, ReplyService.
 * 비공개 소유자를 고르는 파라미터는 받지 않는다(API 명세 A070).
 */
package com.teamplemate.conversation.controller;

import com.teamplemate.agentrun.dto.TraceResponse;
import com.teamplemate.conversation.dto.MessagePage;
import com.teamplemate.conversation.dto.MessageInput;
import com.teamplemate.conversation.dto.MessageResponse;
import com.teamplemate.conversation.entity.Message;
import com.teamplemate.conversation.service.MessageQueryService;
import com.teamplemate.conversation.service.ReplyService;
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
@RequestMapping("/api/v1/rooms/{roomId}/messages")
public class MessageController {

    private final CurrentMemberPort currentMember;
    private final MessageQueryService queries;

    private final ReplyService replies;

    public MessageController(CurrentMemberPort currentMember, MessageQueryService queries, ReplyService replies) {
        this.currentMember = currentMember;
        this.queries = queries;
        this.replies = replies;
    }

    /** A070. */
    @GetMapping
    public MessagePage list(@PathVariable long roomId,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        currentMember.require(roomId);
        return queries.page(roomId, cursor, limit);
    }

    /** A078. 1:1 메시지의 판단 기록도 이 경로로 보며, 본인 것이 아니면 404다. */
    @GetMapping("/{messageId}/trace")
    public TraceResponse trace(@PathVariable long roomId, @PathVariable long messageId) {
        long actor = currentMember.require(roomId).memberId();
        return queries.trace(roomId, messageId, actor);
    }

    /** A071. Idempotency-Key는 필수지만 아직 저장하지 않아 같은 요청을 다시 보내면 메시지가 또 생긴다(#23). */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public MessageResponse reply(@PathVariable long roomId,
            @RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid MessageInput input) {
        long actor = currentMember.require(roomId).memberId();
        Long replyToId = input.replyToMessageId() == null ? null : Long.valueOf(input.replyToMessageId());
        Message saved = replies.reply(roomId, actor, input.text(), replyToId);
        // 팀원이 쓴 말에는 에이전트의 판단 기록이 없다
        return MessageResponse.of(saved, false);
    }
}
