package com.teamplemate.room.service;

import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.dto.RoomResponse;
import com.teamplemate.room.entity.Room;
import com.teamplemate.room.entity.RoomMember;
import com.teamplemate.room.repository.RoomMemberRepository;
import com.teamplemate.room.repository.RoomRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.idempotency.IdempotentResponse;
import com.teamplemate.user.service.UserService;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class RoomCreationService {
    private final RoomRepository rooms;
    private final RoomMemberRepository members;
    private final UserService users;
    private final IdempotencyService idempotency;
    private final EntityManager entities;
    private final Clock clock;
    private final boolean demoEnabled;

    public RoomCreationService(RoomRepository rooms, RoomMemberRepository members, UserService users,
            IdempotencyService idempotency, EntityManager entities, Clock clock,
            @Value("${teamplemate.demo.enabled:false}") boolean demoEnabled) {
        this.rooms = rooms;
        this.members = members;
        this.users = users;
        this.idempotency = idempotency;
        this.entities = entities;
        this.clock = clock;
        this.demoEnabled = demoEnabled;
    }

    public IdempotentResponse<RoomResponse> create(long userId, String key, RoomInput input) {
        // 저장 응답을 돌려줄 때도 탈퇴 사용자는 거절한다.
        users.requireActive(userId);
        return idempotency.execute(idempotency.scope("user:" + userId, "POST", "/api/v1/rooms"),
                key, input, RoomResponse.class, () -> persist(userId, input));
    }

    private IdempotentResponse<RoomResponse> persist(long userId, RoomInput input) {
        validateText(input.name(), 1, 100);
        validateText(input.nickname(), 2, 10);
        if (!Boolean.TRUE.equals(input.shareSchedule()) || !Boolean.TRUE.equals(input.acceptContributionNotice())
                || input.deadlineAt() == null || !input.deadlineAt().toInstant().isAfter(clock.instant())) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        try {
            if (input.timezone() == null || input.timezone().length() > 50) throw new DateTimeException("timezone");
            ZoneId.of(input.timezone());
        } catch (DateTimeException ex) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        Room room = Room.create(input.name(), input.deadlineAt().toInstant(), input.timezone());
        if (demoEnabled) room.enableDemo();
        rooms.saveAndFlush(room);
        RoomMember owner = members.saveAndFlush(RoomMember.owner(room.getId(), userId, input.nickname(), clock.instant()));
        if (rooms.initializeOwner(room.getId(), owner.getId()) != 1) {
            throw new IllegalStateException("방장 초기화에 실패했습니다.");
        }
        // DB의 시각 정밀도와 최초 version이 반영된 DTO를 저장·재응답한다.
        entities.refresh(room);
        return new IdempotentResponse<>(201, RoomResponse.created(room));
    }

    private static void validateText(String text, int min, int max) {
        if (text == null || text.isBlank() || text.codePointCount(0, text.length()) < min
                || text.codePointCount(0, text.length()) > max || text.codePoints().anyMatch(Character::isISOControl)) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
    }
}
