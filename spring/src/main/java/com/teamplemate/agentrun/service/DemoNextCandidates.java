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
 *  - SCHEDULED_CHECK: 방의 다음 고충 처리 시각. 고충이 있든 없든 항상 하나를 낸다(익명성: 방장이 고충의 존재를 알 수 없게).
 *    승인 만료 시각은 후보로 쓰지 않는다. 만료 처리는 이동 중 지나는 시각의 고충 배치가 한다.
 * 지난 시각의 걸러냄은 DemoNextEventPolicy가 한다.
 */
package com.teamplemate.agentrun.service;

import com.teamplemate.agentrun.service.DemoNextEventPolicy.Candidate;
import com.teamplemate.agentrun.service.DemoNextEventPolicy.EventKind;
import com.teamplemate.complaint.service.ComplaintScheduleService;
import com.teamplemate.task.service.TaskQueryService;
import com.teamplemate.vote.service.VoteQueryService;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class DemoNextCandidates {

    // TaskRiskPolicy와 같은 기준(마감 48시간 전, 진행률 50% 미만)
    private static final Duration DUE_SOON_WINDOW = Duration.ofHours(48);
    private static final int LOW_PROGRESS_PERCENT = 50;

    private final VoteQueryService votes;
    private final TaskQueryService tasks;
    private final ComplaintScheduleService complaints;

    public DemoNextCandidates(VoteQueryService votes, TaskQueryService tasks, ComplaintScheduleService complaints) {
        this.votes = votes;
        this.tasks = tasks;
        this.complaints = complaints;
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
            candidates.add(new Candidate(task.dueAt(), EventKind.TASK_OVERDUE));
            if (task.progressPercent() < LOW_PROGRESS_PERCENT) {
                candidates.add(new Candidate(task.dueAt().minus(DUE_SOON_WINDOW), EventKind.TASK_DUE_SOON));
            }
        }
        // 고충 유무와 무관하게 항상 하나를 낸다(익명성: 응답이 고충 존재에 따라 달라지면 안 된다)
        candidates.add(new Candidate(complaints.nextBatchAfter(roomId, now), EventKind.SCHEDULED_CHECK));
        return candidates;
    }
}
