/*
 * 게시 전 확인 카드 외부 API(A076 조회, A077 승인·거절). 권한은 REPORTER(제보자 본인만, 그 밖은 404).
 *
 * 누가 부르나: 모바일 PWA.
 * 무엇을 부르나: CurrentMemberPort로 방 구성원인지 먼저 확인한 뒤 ApprovalService.
 */
package com.teamplemate.complaint.controller;

import com.teamplemate.complaint.dto.ApprovalDecisionRequest;
import com.teamplemate.complaint.dto.ApprovalResponseDto;
import com.teamplemate.complaint.service.ApprovalService;
import com.teamplemate.shared.port.CurrentMemberPort;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/approvals/me/{approvalId}")
public class ApprovalController {

    private final CurrentMemberPort currentMember;
    private final ApprovalService approvals;

    public ApprovalController(CurrentMemberPort currentMember, ApprovalService approvals) {
        this.currentMember = currentMember;
        this.approvals = approvals;
    }

    /** A076. */
    @GetMapping
    public ApprovalResponseDto get(@PathVariable long roomId, @PathVariable long approvalId) {
        long actor = currentMember.require(roomId).memberId();
        return approvals.get(roomId, actor, approvalId);
    }

    /** A077. Idempotency-Key는 필수지만 아직 저장하지 않는다(#23). */
    @PutMapping("/response")
    public ApprovalResponseDto respond(@PathVariable long roomId, @PathVariable long approvalId,
            @RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid ApprovalDecisionRequest request) {
        long actor = currentMember.require(roomId).memberId();
        return approvals.respond(roomId, actor, approvalId, request);
    }
}
