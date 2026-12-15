/*
 * 방의 업무 이력을 report에 값(TaskEventFact)으로 내주는 조회 서비스.
 * report가 task 엔티티와 저장소를 직접 쓰지 않게 하는 경계다. 읽기 전용이다.
 */
package com.teamplemate.task.service;

import com.teamplemate.task.repository.TaskEventRepository;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
public class TaskEventHistoryService {

    private final TaskEventRepository events;

    public TaskEventHistoryService(TaskEventRepository events) {
        this.events = events;
    }

    /** @return 이 방 업무들의 이력. (occurredAt, id) 오름차순이고 다른 방의 이력은 없다 */
    public List<TaskEventFact> eventsOfRoom(long roomId) {
        return events.findByRoomIdOrderByOccurredAtAscIdAsc(roomId).stream()
                .map(e -> new TaskEventFact(e.getId(), e.getTaskId(), e.getActorMemberId(), e.getKind(),
                        payloadCopy(e.getPayload()), e.getOccurredAt()))
                .toList();
    }

    // payload에는 null 값이 있을 수 있다(예: previousAssigneeMemberId). Map.copyOf는 null을 거절하므로 null을 허용하는 복사를 쓴다
    private static Map<String, Object> payloadCopy(Map<String, Object> payload) {
        return payload == null ? new LinkedHashMap<>() : new LinkedHashMap<>(payload);
    }
}
