/*
 * 팀원별 업무량·가용 시간 조회 유스케이스.
 *
 * 누가 부르나: TaskAssignmentService(A094·A101 배분 점수), conversation의 MemberWorkloadService(A093).
 * 무엇을 부르나: TaskQueryService.openTasks(열린 업무), AssigneeCandidatePort(가용 시간, A 도메인),
 *              WorkloadPolicy(기간 몫).
 * 업무량은 LLM이 아니라 코드가 계산한다(CLAUDE.md 7절).
 */
package com.teamplemate.task.service;

import com.teamplemate.task.port.AssigneeCandidatePort;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class WorkloadService {

    private final TaskQueryService tasks;
    private final AssigneeCandidatePort candidates;
    private final WorkloadPolicy workloadPolicy;

    public WorkloadService(TaskQueryService tasks, AssigneeCandidatePort candidates, WorkloadPolicy workloadPolicy) {
        this.tasks = tasks;
        this.candidates = candidates;
        this.workloadPolicy = workloadPolicy;
    }

    /**
     * 팀원 한 명의 업무량과 가용 시간.
     *
     * @param availableMinutes until까지의 가용 시간(분). 시험 주간이면 절반(버림)을 반영한 값
     * @param assignedMinutes  until까지의 기간 몫 업무량(분)
     * @param examAdjusted     시험 주간이라 절반으로 줄였는지
     */
    public record MemberWorkload(long memberId, int availableMinutes, int assignedMinutes, boolean examAdjusted) {
    }

    /**
     * 팀원별 업무량(분): 수락해 맡고 있는 활성 업무 중 끝나지 않은 것의 기간 몫 합.
     * 업무가 없는 팀원은 키가 없다. now는 호출자가 until을 정할 때 읽은 방 시각이다.
     */
    @Transactional(readOnly = true)
    public Map<Long, Integer> assignedMinutes(long roomId, Instant now, Instant until) {
        return sum(tasks.openTasks(roomId), now, until);
    }

    /**
     * 방의 활성 멤버 전원의 업무량과 가용 시간(memberId 오름차순이라 결과 순서가 늘 같다).
     * 가용 시간과 업무량은 같은 until까지 센다.
     *
     * @param open 호출자가 until을 고를 때 읽은 열린 업무 목록. 다시 읽지 않아 창과 계산이 어긋나지 않는다
     * @param now  그때 읽은 방 시각
     */
    @Transactional(readOnly = true)
    public List<MemberWorkload> memberWorkloads(long roomId, List<TaskQueryService.OpenTask> open, Instant now,
            Instant until) {
        Map<Long, Integer> assigned = sum(open, now, until);
        return candidates.findActiveProfiles(roomId, until).stream()
                .sorted(Comparator.comparingLong(AssigneeCandidatePort.AssigneeProfile::memberId))
                .map(profile -> new MemberWorkload(profile.memberId(),
                        AssignmentScorePolicy.reflectedMinutes(profile.availableMinutes(), profile.examWeek()),
                        assigned.getOrDefault(profile.memberId(), 0), profile.examWeek()))
                .toList();
    }

    private Map<Long, Integer> sum(List<TaskQueryService.OpenTask> open, Instant now, Instant until) {
        Map<Long, Integer> minutes = new HashMap<>();
        for (TaskQueryService.OpenTask task : open) {
            // 제안만 하고 수락하지 않은 업무는 담당자가 없어 세지 않는다
            if (task.assigneeMemberId() == null) {
                continue;
            }
            int share = workloadPolicy.minutesIn(task.estimatedMinutes(), task.progressPercent(), task.dueAt(),
                    now, until);
            // 합이 int를 넘으면 최댓값에서 멈춘다
            minutes.merge(task.assigneeMemberId(), share,
                    (a, b) -> (int) Math.min((long) a + b, Integer.MAX_VALUE));
        }
        return minutes;
    }
}
