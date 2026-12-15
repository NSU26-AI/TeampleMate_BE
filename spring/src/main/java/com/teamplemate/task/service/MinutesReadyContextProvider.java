/*
 * MINUTES_READY 실행의 문맥 제공자: 확정한 회의에서 나온, 담당 제안이 없는 할 일을 AI에 넘긴다(이슈 #85).
 *
 * 키 = "회의ID:회의록 버전"(TaskCreationService.createFromMinutes가 만든다). 값 = {taskIds: "12,13,14"}.
 * 누가 부르나: AgentRunService.claim. 무엇을 부르나: task의 TaskRepository.
 * 키 형식이 틀렸거나, 이 방에 대상 할 일이 없으면(다른 방의 회의 포함) 빈 맵을 돌려준다.
 * 버전은 실행을 구분하는 데만 쓰고 조회에는 쓰지 않는다. 대상은 claim 시점에 다시 읽으므로
 * 그사이 제안되거나 취소된 할 일은 빠진다.
 */
package com.teamplemate.task.service;

import com.teamplemate.agentrun.service.TriggerContextProvider;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.task.repository.TaskRepository;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class MinutesReadyContextProvider implements TriggerContextProvider {

    // 회의 ID는 long 범위를 넘지 않게 18자리까지만 받는다(파싱 예외 방지)
    private static final Pattern KEY = Pattern.compile("([1-9][0-9]{0,17}):[0-9]{1,9}");

    // 한 실행의 쓰기는 3회까지(PRD, CLAUDE.md 7절)라 제안할 수 있는 만큼만 넘긴다
    private static final int MAX_TASKS = 3;

    private final TaskRepository tasks;

    public MinutesReadyContextProvider(TaskRepository tasks) {
        this.tasks = tasks;
    }

    @Override
    public boolean supports(TriggerType trigger) {
        return trigger == TriggerType.MINUTES_READY;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, String> contextFor(long roomId, String triggerKey) {
        Matcher key = KEY.matcher(triggerKey);
        if (!key.matches()) {
            return Map.of();
        }
        // roomId를 함께 걸어 다른 방의 회의는 결과가 비게 된다(방 경계)
        String taskIds = tasks.findUnofferedByMeeting(roomId, Long.parseLong(key.group(1))).stream()
                .limit(MAX_TASKS)
                .map(task -> String.valueOf(task.getId()))
                .collect(Collectors.joining(","));
        return taskIds.isEmpty() ? Map.of() : Map.of("taskIds", taskIds);
    }
}
