package com.teamplemate.room.port;

import com.teamplemate.meeting.port.MeetingAvailabilityPort;
import com.teamplemate.meeting.service.MeetingSlotCalculator.Busy;
import com.teamplemate.room.service.BusySlotService;
import com.teamplemate.room.service.RoomLookupService;
import com.teamplemate.room.service.RoomLookupService.MemberUser;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.user.service.UserService;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/** 회의 후보가 방의 활성 팀원과 확정 일정의 바쁜 구간을 조회할 때 쓰는 어댑터. */
@Component
public class MeetingAvailabilityAdapter implements MeetingAvailabilityPort {
    private static final Duration MAX_BUSY_RANGE = Duration.ofDays(366);

    private final RoomLookupService rooms;
    private final UserService users;
    private final BusySlotService busySlots;

    public MeetingAvailabilityAdapter(RoomLookupService rooms, UserService users, BusySlotService busySlots) {
        this.rooms = rooms;
        this.users = users;
        this.busySlots = busySlots;
    }

    @Override
    public List<Busy> busy(long roomId, Set<Long> memberIds, Instant from, Instant to) {
        var active = rooms.activeMemberUsers(roomId).stream()
                .filter(member -> memberIds.contains(member.memberId())).toList();
        var activeUsers = users.activeSkills(active.stream().map(MemberUser::userId).toList());
        if (active.size() != memberIds.size() || active.stream().anyMatch(m -> !activeUsers.containsKey(m.userId()))) {
            throw new ApiException(ErrorCode.INVALID_STATE, "회의 참석 예정자 중 활성 팀원이 아닌 사람이 있습니다.");
        }

        var result = new ArrayList<Busy>();
        for (Instant start = from; start.isBefore(to);) {
            Instant end = Duration.between(start, to).compareTo(MAX_BUSY_RANGE) <= 0 ? to : start.plus(MAX_BUSY_RANGE);
            for (var slot : busySlots.busySlots(roomId, start, end)) {
                long memberId = Long.parseLong(slot.memberId());
                if (memberIds.contains(memberId)) {
                    result.add(new Busy(memberId, slot.startsAt(), slot.endsAt()));
                }
            }
            start = end;
        }
        return List.copyOf(result);
    }
}
