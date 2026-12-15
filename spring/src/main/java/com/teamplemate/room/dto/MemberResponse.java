package com.teamplemate.room.dto;

import com.teamplemate.room.entity.RoomMember;
import java.util.List;

public record MemberResponse(String id, String nickname, String role, String status, List<String> skills,
        boolean isMe) {
    public static MemberResponse of(RoomMember member, List<String> skills, boolean isMe) {
        return new MemberResponse(member.getId().toString(), member.nickname(), member.role().name(),
                member.status().name(), List.copyOf(skills), isMe);
    }
}
