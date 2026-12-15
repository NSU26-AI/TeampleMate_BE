package com.teamplemate.room.service;

import com.teamplemate.room.dto.MemberResponse;
import com.teamplemate.room.entity.RoomMember;
import com.teamplemate.room.repository.RoomMemberRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.CurrentMemberPort;
import com.teamplemate.user.service.UserService;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RoomMemberListService {
    private final RoomMemberRepository members;
    private final CurrentMemberPort currentMember;
    private final UserService users;

    public RoomMemberListService(RoomMemberRepository members, CurrentMemberPort currentMember, UserService users) {
        this.members = members;
        this.currentMember = currentMember;
        this.users = users;
    }

    @Transactional(readOnly = true)
    public List<MemberResponse> list(String value) {
        long roomId = roomId(value);
        long currentMemberId = currentMember.require(roomId).memberId();
        var found = members.findByRoomIdAndStatusOrderByCreatedAtDescIdDesc(roomId, RoomMember.Status.ACTIVE);
        var skills = users.activeSkills(found.stream().map(RoomMember::userId).toList());
        return found.stream().filter(member -> skills.containsKey(member.userId()))
                .map(member -> MemberResponse.of(member, skills.get(member.userId()),
                        member.getId() == currentMemberId)).toList();
    }

    private static long roomId(String value) {
        try {
            if (value == null || !value.matches("[1-9][0-9]{0,18}")) throw new NumberFormatException();
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
    }
}
