package com.teamplemate.room.service;

import com.teamplemate.room.dto.MemberName;
import com.teamplemate.room.dto.MemberResponse;
import com.teamplemate.room.entity.RoomMember;
import com.teamplemate.room.repository.RoomMemberRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.CurrentMemberPort;
import com.teamplemate.user.service.UserService;
import java.util.List;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RoomMemberNameService {
    private final RoomMemberRepository members;
    private final CurrentMemberPort currentMember;
    private final UserService users;

    public RoomMemberNameService(RoomMemberRepository members, CurrentMemberPort currentMember, UserService users) {
        this.members = members;
        this.currentMember = currentMember;
        this.users = users;
    }

    @Transactional
    public MemberResponse rename(String value, MemberName input) {
        long roomId = roomId(value);
        long memberId = currentMember.require(roomId).memberId();
        RoomMember member = members.findByRoomIdAndIdAndStatus(roomId, memberId, RoomMember.Status.ACTIVE)
                .orElseThrow(() -> new ApiException(ErrorCode.FORBIDDEN));
        member.rename(input.nickname());
        try {
            members.flush();
        } catch (DataIntegrityViolationException ex) {
            for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
                if (cause instanceof ConstraintViolationException constraint
                        && "room_members_room_id_nickname_key".equals(constraint.getConstraintName())) {
                    throw new ApiException(ErrorCode.NICKNAME_TAKEN);
                }
            }
            throw ex;
        }
        return MemberResponse.of(member, users.activeSkills(List.of(member.userId()))
                .getOrDefault(member.userId(), List.of()), true);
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
