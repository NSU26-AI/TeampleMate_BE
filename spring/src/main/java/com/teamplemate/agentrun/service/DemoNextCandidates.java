/*
 * "다음 상황으로"의 후보 시각 수집(이슈 #149). 방의 예정 시각을 여러 도메인의 서비스에서 모아 DemoNextEventPolicy에 넘길 목록으로 만든다.
 *
 * 누가 부르나: DemoAdvanceService.next(멱등 콜백 안, 방 행을 잠근 뒤).
 * 무엇을 부르나: VoteQueryService(열린 투표 마감), TaskQueryService(열린 할 일), ComplaintScheduleService(고충 처리·승인 만료).
 *               다른 도메인의 repository는 쓰지 않고 소유자의 서비스만 부른다(CLAUDE.md 4절).
 *
 * 후보 종류:
 *  - VOTE_CLOSE: 열린 투표의 closesAt
 *  - TASK_DUE_SOON: 진행률 50% 미만 미완료 할 일의 dueAt - 48h (TaskRiskPolicy의 "48시간 이내 + 50% 미만"이 시작되는 시각)
 *  - TASK_OVERDUE: 미완료 할 일의 dueAt (이 시각이 지나면 마감 지남)
 *  - TASK_RISKY: 이미 위험한(마감 지남, 또는 48시간 이내+진행률 50% 미만) 담당 할 일이 있을 때 에이전트가 말할 시점.
 *    그 담당자에게 오늘(방 현지 날짜) 아직 안 물었으면 다음 정각, 이미 물었으면 방 현지 다음 날 00:00 이후 첫 정각이다
 *    (팔로업은 같은 사람에게 하루 1회, 방 현지 날짜 기준이라서). 마감 역산 후보는 이미 지난 시각이라 못 쓰기 때문에 필요하다.
 *  - TASK_*는 모두 담당자가 있는 할 일만 낸다. 담당자가 없으면 에이전트가 물을 사람이 없어 이동해도 말하지 않는다.
 *  - SCHEDULED_CHECK: 방의 다음 고충 처리 시각. 고충이 있든 없든 항상 하나를 낸다(익명성: 방장이 고충의 존재를 알 수 없게).
 *    승인 만료 시각은 후보로 쓰지 않는다. 만료 처리는 이동 중 지나는 시각의 고충 배치가 한다.
 * 지난 시각의 걸러냄은 DemoNextEventPolicy가 한다.
 */
package com.teamplemate.agentrun.service;

import com.teamplemate.agentrun.service.DemoNextEventPolicy.Candidate;
import com.teamplemate.agentrun.service.DemoNextEventPolicy.EventKind;
import com.teamplemate.complaint.service.ComplaintScheduleService;
import com.teamplemate.conversation.service.FollowupService;
import com.teamplemate.conversation.service.RiskyTaskService;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.task.service.TaskQueryService;
import com.teamplemate.vote.service.VoteQueryService;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class DemoNextCandidates {

    // TaskRiskPolicy와 같은 기준(마감 48시간 전, 진행률 50% 미만)
    private static final Duration DUE_SOON_WINDOW = Duration.ofHours(48);
    private static final int LOW_PROGRESS_PERCENT = 50;

    private final VoteQueryService votes;
    private final TaskQueryService tasks;
    private final ComplaintScheduleService complaints;
    private final RiskyTaskService riskyTasks;
    private final FollowupService followups;
    private final RoomClockPort clock;

    public DemoNextCandidates(VoteQueryService votes, TaskQueryService tasks, ComplaintScheduleService complaints,
            RiskyTaskService riskyTasks, FollowupService followups, RoomClockPort clock) {
        this.votes = votes;
        this.tasks = tasks;
        this.complaints = complaints;
        this.riskyTasks = riskyTasks;
        this.followups = followups;
        this.clock = clock;
    }

    /**
     * @param roomId 방 ID
     * @param now    방의 현재 시각(고충 처리 시각 계산의 기준)
     * @return 이 방의 모든 후보. 비어 있을 수 있다
     */
    public List<Candidate> collect(long roomId, Instant now) {
        List<Candidate> candidates = new ArrayList<>();
        votes.openCloseTimes(roomId).forEach(at -> candidates.add(new Candidate(at, EventKind.VOTE_CLOSE)));
        for (TaskQueryService.OpenTask task : tasks.openTasks(roomId)) {
            // 담당자 없는 할 일은 에이전트가 질문할 수 없어 이동할 이유가 되지 않는다
            if (task.assigneeMemberId() == null) {
                continue;
            }
            candidates.add(new Candidate(task.dueAt(), EventKind.TASK_OVERDUE));
            if (task.progressPercent() < LOW_PROGRESS_PERCENT) {
                candidates.add(new Candidate(task.dueAt().minus(DUE_SOON_WINDOW), EventKind.TASK_DUE_SOON));
            }
        }
        addRiskyCandidate(candidates, roomId, now);
        // 고충 유무와 무관하게 항상 하나를 낸다(익명성: 응답이 고충 존재에 따라 달라지면 안 된다)
        candidates.add(new Candidate(complaints.nextBatchAfter(roomId, now), EventKind.SCHEDULED_CHECK));
        return candidates;
    }

    // 위험한 담당 할 일이 있으면 에이전트가 말할 시점 후보 하나를 더한다(방 안의 담당자별로 따지지 않고 가장 이른 것만 필요하다)
    private void addRiskyCandidate(List<Candidate> candidates, long roomId, Instant now) {
        Set<String> assignees = new java.util.HashSet<>();
        riskyTasks.list(roomId).forEach(risky -> {
            if (risky.assigneeMemberId() != null) {
                assignees.add(risky.assigneeMemberId());
            }
        });
        if (assignees.isEmpty()) {
            return;
        }
        ZoneId zone = clock.roomZone(roomId);
        LocalDate today = LocalDate.ofInstant(now, zone);
        Set<Long> askedToday = followups.membersAskedOn(roomId, today);
        boolean someoneNotAsked = assignees.stream().anyMatch(id -> !askedToday.contains(Long.valueOf(id)));
        // 아직 안 물은 담당자가 있으면 다음 정각(now 이후 첫 정각), 모두 이미 물었으면 방 현지 다음 날 00:00
        Instant at = someoneNotAsked
                ? now.truncatedTo(ChronoUnit.HOURS).plus(1, ChronoUnit.HOURS)
                : today.plusDays(1).atStartOfDay(zone).toInstant();
        candidates.add(new Candidate(at, EventKind.TASK_RISKY));
    }
}
