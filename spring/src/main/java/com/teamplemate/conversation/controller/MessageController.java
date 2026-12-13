/*
 * 팀 대화 외부 API(A070 조회). 권한은 MEMBER.
 *
 * 누가 부르나: 모바일 PWA.
 * 무엇을 부르나: CurrentMemberPort로 방 구성원인지 먼저 확인한 뒤 MessageQueryService.
 * 비공개 소유자를 고르는 파라미터는 받지 않는다(API 명세 A070).
 */
package com.teamplemate.conversation.controller;

import com.teamplemate.conversation.dto.MessagePage;
import com.teamplemate.conversation.service.MessageQueryService;
import com.teamplemate.shared.port.CurrentMemberPort;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/messages")
public class MessageController {

    private final CurrentMemberPort currentMember;
    private final MessageQueryService queries;

    public MessageController(CurrentMemberPort currentMember, MessageQueryService queries) {
        this.currentMember = currentMember;
        this.queries = queries;
    }

    /** A070. */
    @GetMapping
    public MessagePage list(@PathVariable long roomId,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        currentMember.require(roomId);
        return queries.page(roomId, cursor, limit);
    }
}
