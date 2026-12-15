/*
 * 담당 후보 어댑터: AssigneeCandidatePort의 실제 구현(이슈 #109).
 *
 * 누가 부르나: task 서비스의 배분 유스케이스(담당 제안 A094 rank_assignees, 업무량 조회 A093, 재배분).
 *              여기서 만든 프로필에 현재 업무량을 합쳐 AssignmentScorePolicy가 점수를 계산한다.
 * 무엇을 부르나: A 도메인의 service만 부른다(repository·entity 직접 사용 금지).
 *   - RoomLookupService.activeMemberUsers: 방의 ACTIVE 팀원과 사용자 ID 짝
 *   - UserService.activeSkills: ACTIVE 사용자의 스킬(결과에 없는 사용자는 탈퇴 등 비활성)
 *   - BusySlotService.busySlots: 확정(CONFIRMED) 시간표 기준 바쁜 구간
 *   - RoomClockPort: 방 기준의 지금과 시간대(데모 시간 이동 반영)
 *
 * 가용 시간 규칙(사용자 결정 A): 매일 방 시간대 09:00~22:00 창에서 바쁜 구간을 뺀다.
 * 계산은 순수 정책 AvailabilityPolicy가 한다(PRD: 배분 계산은 Spring 코드가 한다).
 */
package com.teamplemate.task.port;

import com.teamplemate.room.dto.BusySlot;
import com.teamplemate.room.service.BusySlotService;
import com.teamplemate.room.service.RoomLookupService;
import com.teamplemate.room.service.RoomLookupService.MemberUser;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.task.service.AvailabilityPolicy;
import com.teamplemate.task.service.AvailabilityPolicy.Busy;
import com.teamplemate.user.service.UserService;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class RoomAssigneeCandidateAdapter implements AssigneeCandidatePort {

    // 바쁨 조회(A030)의 최대 구간과 같다. AvailabilityPolicy도 이 길이까지만 센다
    private static final Duration MAX_RANGE = Duration.ofDays(366);

    private final RoomLookupService rooms;
    private final UserService users;
    private final BusySlotService busySlots;
    private final RoomClockPort roomClock;

    public RoomAssigneeCandidateAdapter(RoomLookupService rooms, UserService users, BusySlotService busySlots,
            RoomClockPort roomClock) {
        this.rooms = rooms;
        this.users = users;
        this.busySlots = busySlots;
        this.roomClock = roomClock;
    }

    /**
     * @param roomId 방 ID
     * @param until  가용 시간을 셀 마지막 시각. 방의 지금 이전이거나 같으면 모두 0분이다
     * @return ACTIVE 팀원의 프로필(memberId 오름차순). 탈퇴 등 비활성 사용자는 뺀다
     */
    @Override
    public List<AssigneeProfile> findActiveProfiles(long roomId, Instant until) {
        Instant from = roomClock.roomNow(roomId);
        ZoneId zone = roomClock.roomZone(roomId);

        // activeMemberUsers가 memberId 오름차순이라 결과 순서도 그대로 유지된다
        List<MemberUser> members = rooms.activeMemberUsers(roomId);
        Map<Long, List<String>> skills = users.activeSkills(members.stream().map(MemberUser::userId).toList());

        // 지난 시각이면 바쁨을 조회할 필요가 없다(전원 0분). 불필요한 DB 조회를 피한다
        Map<String, List<Busy>> busyByMember = new HashMap<>();
        if (until.isAfter(from)) {
            Instant to = until.isAfter(from.plus(MAX_RANGE)) ? from.plus(MAX_RANGE) : until;
            for (BusySlot slot : busySlots.busySlots(roomId, from, to)) {
                busyByMember.computeIfAbsent(slot.memberId(), k -> new ArrayList<>())
                        .add(new Busy(slot.startsAt(), slot.endsAt()));
            }
        }

        List<AssigneeProfile> result = new ArrayList<>();
        for (MemberUser member : members) {
            List<String> memberSkills = skills.get(member.userId());
            if (memberSkills == null) {
                continue; // activeSkills에 없다 = 비활성 사용자이므로 후보가 아니다
            }
            List<Busy> busy = busyByMember.getOrDefault(String.valueOf(member.memberId()), List.of());
            int minutes = AvailabilityPolicy.availableMinutes(from, until, zone, busy);
            // examWeek=false: 시험 일정은 수업 외 일정(F-03, P1)에 들어가는데 아직 그 데이터가 없다.
            // 데이터가 생기면 이 자리에서 계산한다. 절반 처리는 점수 정책이 한 번만 한다.
            result.add(new AssigneeProfile(member.memberId(), Set.copyOf(memberSkills), minutes, false));
        }
        return List.copyOf(result);
    }
}
