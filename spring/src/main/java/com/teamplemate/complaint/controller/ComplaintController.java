/*
 * 내 고충 조회 외부 API(A074 목록, A075 상태). 제보자 본인만 본다. 팀·관리자용 목록은 만들지 않는다.
 *
 * 누가 부르나: 모바일 PWA.
 * 무엇을 부르나: CurrentMemberPort로 방 구성원인지 먼저 확인한 뒤 ComplaintQueryService.
 */
package com.teamplemate.complaint.controller;

import com.teamplemate.complaint.dto.ComplaintResponse;
import com.teamplemate.complaint.service.ComplaintQueryService;
import com.teamplemate.shared.port.CurrentMemberPort;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/complaints/me")
public class ComplaintController {

    private final CurrentMemberPort currentMember;
    private final ComplaintQueryService queries;

    public ComplaintController(CurrentMemberPort currentMember, ComplaintQueryService queries) {
        this.currentMember = currentMember;
        this.queries = queries;
    }

    /** A074. 응답은 봉투 없는 배열이다(openapi Operation74Response). */
    @GetMapping
    public List<ComplaintResponse> list(@PathVariable long roomId) {
        long actor = currentMember.require(roomId).memberId();
        return queries.mine(roomId, actor);
    }

    /** A075. */
    @GetMapping("/{complaintId}")
    public ComplaintResponse get(@PathVariable long roomId, @PathVariable long complaintId) {
        long actor = currentMember.require(roomId).memberId();
        return queries.get(roomId, actor, complaintId);
    }
}
