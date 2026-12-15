package com.teamplemate.room.controller;

import com.teamplemate.room.dto.RoomPhaseInput;
import com.teamplemate.room.dto.RoomPhaseResponse;
import com.teamplemate.room.service.RoomPhaseService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/phase")
public class RoomPhaseController {
    private final RoomPhaseService phases;

    public RoomPhaseController(RoomPhaseService phases) {
        this.phases = phases;
    }

    @PutMapping
    public RoomPhaseResponse transition(@PathVariable String roomId, @RequestBody @Valid RoomPhaseInput input) {
        return phases.transition(roomId, input);
    }
}
