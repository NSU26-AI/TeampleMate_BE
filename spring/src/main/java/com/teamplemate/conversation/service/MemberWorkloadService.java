/*
 * 팀원 업무량 조회 유스케이스(A093 get_member_workload).
 *
 * 누가 부르나: WorkloadToolController.
 * 무엇을 부르나: task 도메인의 TaskQueryService.openTasks와 WorkloadService(다른 도메인의 저장소는 직접 쓰지 않는다),
 *              MilestonePort(마일스톤 마감, A 도메인), RoomClockPort(방 기준 시각·timezone).
 * 이 클래스는 "어느 시각까지 셀지"를 정하고, 분량 계산은 task 쪽 코드가 한다.
 */
package com.teamplemate.conversation.service;

import com.teamplemate.conversation.dto.WorkloadResponse;
import com.teamplemate.conversation.port.MilestonePort;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.task.service.TaskQueryService;
import com.teamplemate.task.service.WorkloadPolicy;
import com.teamplemate.task.service.WorkloadService;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MemberWorkloadService {

    private final TaskQueryService tasks;
    private final WorkloadService workloads;
    private final MilestonePort milestones;
    private final RoomClockPort clock;

    public MemberWorkloadService(TaskQueryService tasks, WorkloadService workloads, MilestonePort milestones,
            RoomClockPort clock) {
        this.tasks = tasks;
        this.workloads = workloads;
        this.milestones = milestones;
        this.clock = clock;
    }

    /** 방의 활성 멤버 전원의 업무량. 후보가 없으면 빈 목록. */
    @Transactional(readOnly = true)
    public List<WorkloadResponse> list(long roomId) {
        // 방 시각과 열린 업무는 한 번만 읽어 창 선택과 업무량 계산에 함께 쓴다
        Instant now = clock.roomNow(roomId);
        List<TaskQueryService.OpenTask> open = tasks.openTasks(roomId);
        return workloads.memberWorkloads(roomId, open, now, windowEnd(roomId, open, now)).stream()
                .map(member -> new WorkloadResponse(String.valueOf(member.memberId()), member.availableMinutes(),
                        member.assignedMinutes(), member.examAdjusted()))
                .toList();
    }

    // 업무량을 셀 기간의 끝을 고른다(이슈 #28). 우선순위: 다음 마일스톤 -> 가장 늦은 열린 마감 -> 7일 뒤
    private Instant windowEnd(long roomId, List<TaskQueryService.OpenTask> open, Instant now) {
        ZoneId zone = clock.roomZone(roomId);
        // "오늘"은 UTC가 아니라 방의 날짜다
        LocalDate today = LocalDate.ofInstant(now, zone);

        // 1. 열린 업무(담당 여부 무관)의 마일스톤 중 오늘을 포함해 가장 가까운 날의 끝(= 다음 날 0시)
        Optional<LocalDate> milestoneDay = open.stream()
                .map(TaskQueryService.OpenTask::milestoneId)
                .filter(Objects::nonNull)
                .distinct()
                .flatMap(milestoneId -> milestones.dueOn(roomId, milestoneId).stream())
                .filter(dueOn -> !dueOn.isBefore(today))
                .min(Comparator.naturalOrder());
        if (milestoneDay.isPresent()) {
            return milestoneDay.get().plusDays(1).atStartOfDay(zone).toInstant();
        }

        // 2. 가장 늦은 열린 마감. 3. 그것도 없거나 지났으면 지금부터 7일
        return open.stream()
                .map(TaskQueryService.OpenTask::dueAt)
                .max(Comparator.naturalOrder())
                .filter(latest -> latest.isAfter(now))
                .orElseGet(() -> now.plus(WorkloadPolicy.DEFAULT_WINDOW));
    }
}
