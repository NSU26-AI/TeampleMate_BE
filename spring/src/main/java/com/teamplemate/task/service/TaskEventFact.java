/*
 * 기여 집계가 읽는 업무 이력 한 건의 값 표현.
 * task_events 행을 엔티티가 아니라 이 불변 값으로 넘겨, report가 task 엔티티를 직접 쓰지 않게 한다.
 */
package com.teamplemate.task.service;

import com.teamplemate.task.entity.TaskEventKind;
import java.time.Instant;
import java.util.Map;

public record TaskEventFact(long id, long taskId, Long actorMemberId, TaskEventKind kind,
        Map<String, Object> payload, Instant occurredAt) {
}
