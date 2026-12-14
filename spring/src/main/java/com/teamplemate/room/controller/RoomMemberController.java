package com.teamplemate.room.controller;

import com.teamplemate.room.dto.MemberResponse;
import com.teamplemate.room.dto.MemberName;
import com.teamplemate.room.service.RoomMemberListService;
import com.teamplemate.room.service.RoomMemberNameService;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/members")
public class RoomMemberController {
    private final RoomMemberListService members;
    private final RoomMemberNameService names;
    public RoomMemberController(RoomMemberListService members, RoomMemberNameService names) {
        this.members = members;
        this.names = names;
    }

    @GetMapping
    public List<MemberResponse> list(@PathVariable String roomId) {
        return members.list(roomId);
    }

    @PatchMapping("/me")
    public MemberResponse rename(@PathVariable String roomId, @Valid @RequestBody MemberName input) {
        return names.rename(roomId, input);
    }
}
