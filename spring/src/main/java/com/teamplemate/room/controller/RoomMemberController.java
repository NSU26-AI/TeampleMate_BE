package com.teamplemate.room.controller;

import com.teamplemate.room.dto.MemberResponse;
import com.teamplemate.room.service.RoomMemberListService;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/members")
public class RoomMemberController {
    private final RoomMemberListService members;
    public RoomMemberController(RoomMemberListService members) { this.members = members; }

    @GetMapping
    public List<MemberResponse> list(@PathVariable String roomId) {
        return members.list(roomId);
    }
}
