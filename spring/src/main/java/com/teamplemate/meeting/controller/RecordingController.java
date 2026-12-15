/*
 * 녹음 정리 시작 외부 API(A048).
 *
 * 누가 부르나: 모바일 PWA.
 * 무엇을 부르나: CurrentMemberPort로 방 구성원인지 확인한 뒤 RecordingProcessService를 부른다.
 * 성공은 202 Accepted{jobId,status,pollAfterMs}다. 오류 응답은 BApiExceptionHandler가 만든다.
 */
package com.teamplemate.meeting.controller;

import com.teamplemate.meeting.dto.Accepted;
import com.teamplemate.meeting.dto.FileInput;
import com.teamplemate.meeting.service.RecordingProcessService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.CurrentMemberPort;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/meetings/{meetingId}/recording-processes")
public class RecordingController {

    private final CurrentMemberPort currentMember;
    private final RecordingProcessService processes;

    public RecordingController(CurrentMemberPort currentMember, RecordingProcessService processes) {
        this.currentMember = currentMember;
        this.processes = processes;
    }

    /**
     * A048. 실행 순서: (1) 스프링이 Idempotency-Key 헤더 누락과 @Valid 본문 검증을 메서드 본문보다 먼저 해서 틀리면 400,
     * (2) 본문이 들어와 방 구성원이 아니면 403, (3) 서비스가 회의(404), 상태(409), 파일(404), 동의(409)를 검증한다.
     * 따라서 비구성원이 본문을 틀리게 보내면 403이 아니라 400이다.
     */
    @PostMapping
    public ResponseEntity<Accepted> start(@PathVariable long roomId, @PathVariable long meetingId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody @Valid FileInput request) {
        currentMember.require(roomId);
        var response = processes.start(roomId, meetingId, requesterUserId(), key, request);
        return ResponseEntity.status(response.status()).body(response.body());
    }

    // CurrentMemberPort는 방 구성원 ID만 알려 주므로, 작업 소유자(users.id)는 인증 정보의 JWT subject에서 읽는다
    private static long requesterUserId() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof JwtAuthenticationToken jwt && jwt.getToken().getSubject() != null
                && jwt.getToken().getSubject().matches("[1-9][0-9]{0,17}")) {
            return Long.parseLong(jwt.getToken().getSubject());
        }
        throw new ApiException(ErrorCode.UNAUTHENTICATED);
    }
}
