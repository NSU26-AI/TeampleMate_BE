package com.teamplemate.room.service;

import com.teamplemate.room.entity.RoomMember;
import com.teamplemate.room.repository.RoomMemberRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.user.service.UserService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RoomMemberService {
    private final RoomMemberRepository members;
    private final UserService users;

    public RoomMemberService(RoomMemberRepository members, UserService users) {
        this.members = members;
        this.users = users;
    }

    @Transactional(readOnly = true)
    public MemberAccess requireActive(long roomId, long userId) {
        users.requireActive(userId);
        RoomMember member = members.findByRoomIdAndUserIdAndStatus(roomId, userId, RoomMember.Status.ACTIVE)
                .orElseThrow(() -> new ApiException(ErrorCode.FORBIDDEN));
        return new MemberAccess(member.getId(), member.isOwner());
    }

    public record MemberAccess(long memberId, boolean owner) { }
}
