package com.teamplemate.room.service;

import com.teamplemate.room.dto.JoinRoom;
import com.teamplemate.room.dto.RoomResponse;
import com.teamplemate.room.entity.RoomInvite;
import com.teamplemate.room.entity.RoomMember;
import com.teamplemate.room.port.RoomTaskProgressPort;
import com.teamplemate.room.repository.RoomInviteRepository;
import com.teamplemate.room.repository.RoomMemberRepository;
import com.teamplemate.room.repository.RoomRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.idempotency.IdempotentResponse;
import com.teamplemate.shared.security.TokenSecrets;
import com.teamplemate.timetable.service.TimetableQueryService;
import com.teamplemate.user.service.UserService;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RoomJoinService {
    private final RoomInviteRepository invites;
    private final RoomRepository rooms;
    private final RoomMemberRepository members;
    private final RoomMemberService access;
    private final RoomTaskProgressPort progress;
    private final TimetableQueryService timetables;
    private final UserService users;
    private final IdempotencyService idempotency;
    private final Clock clock;

    public RoomJoinService(RoomInviteRepository invites, RoomRepository rooms, RoomMemberRepository members,
            RoomMemberService access, RoomTaskProgressPort progress, TimetableQueryService timetables,
            UserService users, IdempotencyService idempotency, Clock clock) {
        this.invites = invites;
        this.rooms = rooms;
        this.members = members;
        this.access = access;
        this.progress = progress;
        this.timetables = timetables;
        this.users = users;
        this.idempotency = idempotency;
        this.clock = clock;
    }

    @Transactional
    public IdempotentResponse<RoomResponse> join(long userId, String key, JoinRoom input) {
        users.requireActive(userId);
        if (input == null || !input.shareSchedule() || !input.acceptContributionNotice()) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        RoomMember.validateNickname(input.nickname());
        var result = idempotency.execute(idempotency.scope("user:" + userId, "POST", "/api/v1/room-memberships"),
                key, input, RoomResponse.class, () -> persist(userId, input));
        var invite = lockedInvite(input.token());
        if (invite.isExpiredOrRevoked(clock.instant())) throw new ApiException(ErrorCode.INVITE_EXPIRED);
        access.requireActive(Long.parseLong(result.body().id()), userId);
        return result;
    }

    private IdempotentResponse<RoomResponse> persist(long userId, JoinRoom input) {
        users.requireActive(userId);
        var invite = lockedInvite(input.token());
        long roomId = invite.roomId();
        var room = rooms.lockById(roomId).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        var now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (invite.isExpiredOrRevoked(now)) throw new ApiException(ErrorCode.INVITE_EXPIRED);
        var existing = members.findByRoomIdAndUserId(roomId, userId);
        int status = 200;
        if (existing.isEmpty() || existing.get().status() == RoomMember.Status.LEFT) {
            if (!timetables.hasConfirmed(userId)) throw new ApiException(ErrorCode.TIMETABLE_REQUIRED);
            if (members.existsByRoomIdAndNicknameAndUserIdNot(roomId, input.nickname(), userId)) {
                throw new ApiException(ErrorCode.NICKNAME_TAKEN);
            }
            try {
                if (existing.isPresent()) {
                    existing.get().rejoin(input.nickname(), now);
                } else {
                    members.save(RoomMember.member(roomId, userId, input.nickname(), now));
                }
                members.flush();
            } catch (DataIntegrityViolationException ex) {
                for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
                    if (cause instanceof ConstraintViolationException violation
                            && "room_members_room_id_nickname_key".equals(violation.getConstraintName())) {
                        throw new ApiException(ErrorCode.NICKNAME_TAKEN);
                    }
                }
                throw ex;
            }
            status = 201;
        }
        int percent = progress.progressByRoom(List.of(roomId)).getOrDefault(roomId, 0);
        return new IdempotentResponse<>(status, RoomResponse.overview(room, percent));
    }

    private RoomInvite lockedInvite(String token) {
        if (!TokenSecrets.valid(token)) throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        return invites.findLockedByTokenHash(TokenSecrets.hash(token))
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
    }
}
