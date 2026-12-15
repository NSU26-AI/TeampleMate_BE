package com.teamplemate.room.controller;

import com.teamplemate.room.dto.BusySlot;
import com.teamplemate.room.service.BusySlotService;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/busy-slots")
public class BusySlotController {
    private final BusySlotService slots;
    public BusySlotController(BusySlotService slots) { this.slots = slots; }

    @GetMapping
    public List<BusySlot> get(@PathVariable String roomId, @RequestParam("from") String from,
            @RequestParam("to") String to) {
        return slots.get(roomId, from, to);
    }
}
