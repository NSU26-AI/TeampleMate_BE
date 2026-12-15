package com.teamplemate.timetable.controller;

import com.teamplemate.timetable.dto.Accepted;
import com.teamplemate.timetable.dto.FileInput;
import com.teamplemate.timetable.service.TimetableStartService;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/users/me/timetables")
public class TimetableController {
    private final TimetableStartService start;
    public TimetableController(TimetableStartService start) { this.start = start; }
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Accepted> start(@AuthenticationPrincipal Jwt jwt, @RequestHeader("Idempotency-Key") String key,
            @RequestBody FileInput input) {
        var result = start.start(Long.parseLong(jwt.getSubject()), key, input);
        return ResponseEntity.status(result.status()).body(result.body());
    }
}
