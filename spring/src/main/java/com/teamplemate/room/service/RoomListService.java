package com.teamplemate.room.service;

import com.teamplemate.room.dto.RoomPage;
import com.teamplemate.room.dto.RoomResponse;
import com.teamplemate.room.entity.Room;
import com.teamplemate.room.entity.RoomMember;
import com.teamplemate.room.port.RoomTaskProgressPort;
import com.teamplemate.room.repository.RoomRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.user.service.UserService;
import java.util.List;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RoomListService {
    private final RoomRepository rooms;
    private final UserService users;
    private final RoomTaskProgressPort taskProgress;

    public RoomListService(RoomRepository rooms, UserService users, RoomTaskProgressPort taskProgress) {
        this.rooms = rooms;
        this.users = users;
        this.taskProgress = taskProgress;
    }

    @Transactional(readOnly = true)
    public RoomPage list(long userId, String cursor, String limit) {
        users.requireActive(userId);
        int size = pageSize(limit);
        RoomCursor before = RoomCursor.decode(cursor, userId);
        List<Room> found = before == null
                ? rooms.findForMember(userId, RoomMember.Status.ACTIVE, PageRequest.of(0, size + 1))
                : rooms.findForMemberBefore(userId, RoomMember.Status.ACTIVE, before.createdAt(), before.roomId(),
                        PageRequest.of(0, size + 1));
        List<Room> page = found.subList(0, Math.min(size, found.size()));
        var progress = page.isEmpty() ? java.util.Map.<Long, Integer>of()
                : taskProgress.progressByRoom(page.stream().map(Room::getId).toList());
        List<RoomResponse> items = page.stream()
                .map(room -> RoomResponse.overview(room, progress.getOrDefault(room.getId(), 0))).toList();
        String next = found.size() > size
                ? new RoomCursor(page.getLast().getCreatedAt(), page.getLast().getId()).encode(userId) : null;
        return new RoomPage(items, next);
    }

    private static int pageSize(String value) {
        if (value == null) return 20;
        try {
            if (!value.matches("[0-9]+")) throw new NumberFormatException();
            int size = Integer.parseInt(value);
            if (size < 1 || size > 100) throw new NumberFormatException();
            return size;
        } catch (NumberFormatException ex) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
    }
}
