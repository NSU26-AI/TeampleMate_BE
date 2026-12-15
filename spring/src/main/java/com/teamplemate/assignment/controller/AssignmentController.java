package com.teamplemate.assignment.controller;

import com.teamplemate.assignment.dto.AssignmentConfirm;
import com.teamplemate.assignment.dto.AssignmentInput;
import com.teamplemate.assignment.dto.AssignmentResponse;
import com.teamplemate.assignment.service.AssignmentService;
import com.teamplemate.shared.port.CurrentMemberPort;
import com.teamplemate.timetable.dto.Accepted;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}")
public class AssignmentController {
    private final CurrentMemberPort members;
    private final AssignmentService assignments;
    public AssignmentController(CurrentMemberPort members, AssignmentService assignments) {
        this.members = members; this.assignments = assignments;
    }

    @PostMapping("/assignment-imports")
    public ResponseEntity<Accepted> importAssignment(@PathVariable long roomId,
            @AuthenticationPrincipal Jwt jwt, @RequestHeader("Idempotency-Key") String key,
            @RequestBody @Valid AssignmentInput input) {
        var result = assignments.importAssignment(roomId, Long.parseLong(jwt.getSubject()), members.require(roomId), key, input);
        return ResponseEntity.status(result.status()).body(result.body());
    }

    @GetMapping("/assignment")
    public AssignmentResponse assignment(@PathVariable long roomId) {
        members.require(roomId);
        return assignments.get(roomId);
    }

    @PutMapping("/assignment/confirmation")
    public AssignmentResponse confirm(@PathVariable long roomId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody @Valid AssignmentConfirm request) {
        return assignments.confirm(roomId, members.require(roomId), key, request);
    }
}
