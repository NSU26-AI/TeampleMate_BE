package com.teamplemate.assignment.controller;

import com.teamplemate.assignment.dto.ReadinessResponse;
import com.teamplemate.assignment.service.ReadinessService;
import com.teamplemate.shared.port.CurrentMemberPort;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}")
public class ReadinessController {
    private final CurrentMemberPort members;
    private final ReadinessService readiness;
    public ReadinessController(CurrentMemberPort members, ReadinessService readiness) { this.members = members; this.readiness = readiness; }
    @PostMapping("/readiness-checks")
    public ReadinessResponse check(@PathVariable long roomId, @RequestHeader("Idempotency-Key") @NotBlank String key) {
        return readiness.check(roomId, members.require(roomId), key).body();
    }
    @GetMapping("/readiness")
    public ReadinessResponse latest(@PathVariable long roomId) {
        members.require(roomId);
        return readiness.latest(roomId);
    }
}
