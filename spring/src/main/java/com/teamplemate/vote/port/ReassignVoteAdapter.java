/*
 * task의 ReassignVotePort 구현. 검증이 끝난 선택지를 투표로 저장한다.
 *
 * 누가 부르나: ReassignVoteService(A102). 호출자의 트랜잭션에 참여한다.
 * 무엇을 부르나: VoteService, TaskQueryService(투표 제목에 쓸 할 일 제목).
 */
package com.teamplemate.vote.port;

import com.teamplemate.shared.port.OpenedVote;
import com.teamplemate.task.port.ReassignVotePort;
import com.teamplemate.task.service.TaskQueryService;
import com.teamplemate.vote.entity.VoteKind;
import com.teamplemate.vote.service.NewVote;
import com.teamplemate.vote.service.VoteService;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class ReassignVoteAdapter implements ReassignVotePort {

    private final VoteService votes;
    private final TaskQueryService tasks;

    public ReassignVoteAdapter(VoteService votes, TaskQueryService tasks) {
        this.votes = votes;
        this.tasks = tasks;
    }

    @Override
    public OpenedVote open(long roomId, long taskId, Instant closesAt, Options options) {
        // ReassignVoteService가 만드는 제목과 같아야 한다. 할 일 제목은 200자 이하라 300자를 넘지 않는다
        String title = "‘" + tasks.get(roomId, taskId).title() + "’ 재배분";
        return votes.open(new NewVote(roomId, VoteKind.REASSIGN, taskId, null, title, closesAt,
                options.values().stream()
                        .map(option -> new NewVote.NewOption(option.label(), option.action().name(),
                                parameters(option)))
                        .toList()));
    }

    // 동작에 맞는 값만 저장한다. 결과 처리기(ReassignResultHandler)가 같은 키로 읽는다
    private static Map<String, Object> parameters(Option option) {
        Map<String, Object> parameters = new LinkedHashMap<>();
        switch (option.action()) {
            case POSTPONE -> parameters.put("newDueAt", option.newDueAt().toString());
            case HANDOVER -> parameters.put("targetMemberId", option.targetMemberId());
            case REDUCE_SCOPE -> {
                parameters.put("remainingStepIds", option.remainingStepIds());
                parameters.put("newStepTexts", option.newStepTexts());
            }
        }
        return parameters;
    }
}
