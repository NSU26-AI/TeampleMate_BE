package com.teamplemate.timetable.controller;

import com.teamplemate.timetable.dto.Accepted;
import com.teamplemate.timetable.dto.TimetableResponse;
import com.teamplemate.timetable.service.TimetableQueryService;
import com.teamplemate.timetable.dto.FileInput;
import com.teamplemate.timetable.service.TimetableStartService;
import com.teamplemate.timetable.service.TimetableConfirmService;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/users/me/timetables")
public class TimetableController {
    private final TimetableStartService start;
    private final TimetableQueryService query;
    private final TimetableConfirmService confirm;
    public TimetableController(TimetableStartService start, TimetableQueryService query, TimetableConfirmService confirm) {
        this.start = start; this.query = query; this.confirm = confirm;
    }
    @PutMapping(path = "/{timetableId}/confirmation", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<TimetableResponse> confirm(@AuthenticationPrincipal Jwt jwt, @PathVariable String timetableId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody String body) {
        var result = confirm.confirm(Long.parseLong(jwt.getSubject()), timetableId, key, body);
        return ResponseEntity.status(result.status()).body(result.body());
    }
    @GetMapping("/current")
    public TimetableResponse current(@AuthenticationPrincipal Jwt jwt) {
        return query.current(Long.parseLong(jwt.getSubject()));
    }
    @GetMapping("/{timetableId}")
    public TimetableResponse get(@AuthenticationPrincipal Jwt jwt, @PathVariable String timetableId) {
        return query.get(Long.parseLong(jwt.getSubject()), timetableId);
    }
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Accepted> start(@AuthenticationPrincipal Jwt jwt, @RequestHeader("Idempotency-Key") String key,
            @RequestBody FileInput input) {
        var result = start.start(Long.parseLong(jwt.getSubject()), key, input);
        return ResponseEntity.status(result.status()).body(result.body());
    }
}
