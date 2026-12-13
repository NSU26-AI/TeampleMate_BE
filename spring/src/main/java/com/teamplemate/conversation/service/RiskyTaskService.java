/*
 * 위험한 할 일 조회 유스케이스(A091 list_risky_tasks, F-11).
 *
 * 누가 부르나: RiskyTaskToolController.
 * 무엇을 부르나: task 도메인의 TaskQueryService.openTasks(다른 도메인의 저장소는 직접 쓰지 않는다),
 *              MilestonePort(마일스톤 마감, A 도메인), RoomClockPort(방 기준 시각), TaskRiskPolicy(점수).
 * 위험도는 LLM이 아니라 코드가 계산한다(CLAUDE.md 7절).
 */
package com.teamplemate.conversation.service;

import com.teamplemate.conversation.dto.RiskyTaskResponse;
import com.teamplemate.conversation.port.MilestonePort;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.task.service.TaskQueryService;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RiskyTaskService {

    private final TaskQueryService tasks;
    private final MilestonePort milestones;
    private final RoomClockPort clock;
    private final TaskRiskPolicy riskPolicy;

    public RiskyTaskService(TaskQueryService tasks, MilestonePort milestones, RoomClockPort clock,
            TaskRiskPolicy riskPolicy) {
        this.tasks = tasks;
        this.milestones = milestones;
        this.clock = clock;
        this.riskPolicy = riskPolicy;
    }

    /**
     * 이 방의 끝나지 않은 업무 중 위험한 것만 돌려준다.
     *
     * @return 점수 내림차순, 같은 점수는 taskId 오름차순. 없으면 빈 목록
     */
    @Transactional(readOnly = true)
    public List<RiskyTaskResponse> list(long roomId) {
        // 모든 업무를 같은 "지금"으로 판단한다
        Instant now = clock.roomNow(roomId);
        ZoneId zone = clock.roomZone(roomId);

        // ID를 문자열로 바꾸기 전에 정렬해야 "10"이 "9"보다 앞서지 않는다
        record Scored(TaskQueryService.OpenTask task, TaskRiskPolicy.Risk risk) {
        }
        return tasks.openTasks(roomId).stream()
                // openTasks는 끝난 업무를 이미 뺐으므로 closed=false
                .map(task -> new Scored(task, riskPolicy.evaluate(false, task.progressPercent(), task.dueAt(),
                        milestoneDueOn(roomId, task.milestoneId()), zone, now)))
                .filter(scored -> scored.risk().isRisky())
                .sorted(Comparator.<Scored>comparingInt(scored -> scored.risk().score()).reversed()
                        .thenComparingLong(scored -> scored.task().taskId()))
                .map(scored -> new RiskyTaskResponse(String.valueOf(scored.task().taskId()),
                        scored.risk().score(), scored.risk().reasons(),
                        Objects.toString(scored.task().assigneeMemberId(), null), scored.task().dueAt()))
                .toList();
    }

    // 연결한 마일스톤이 없거나 이 방에서 찾지 못하면 null(위험도에 더하지 않는다)
    private LocalDate milestoneDueOn(long roomId, Long milestoneId) {
        return milestoneId == null ? null : milestones.dueOn(roomId, milestoneId).orElse(null);
    }
}
