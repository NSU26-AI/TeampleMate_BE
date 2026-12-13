/*
 * 업무 변경 기록(task_events)을 남기는 곳. task 도메인의 서비스들이 업무를 바꾸는 트랜잭션 안에서 부른다.
 * 같은 트랜잭션이어야 "업무는 바뀌었는데 근거가 없는" 상태가 생기지 않는다(설계 §5 이력).
 */
package com.teamplemate.task.service;

import com.teamplemate.task.entity.TaskEvent;
import com.teamplemate.task.entity.TaskEventKind;
import com.teamplemate.task.repository.TaskEventRepository;
import java.time.Instant;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TaskEventRecorder {

    private final TaskEventRepository events;

    public TaskEventRecorder(TaskEventRepository events) {
        this.events = events;
    }

    /**
     * 이력 한 건을 저장한다. 호출자의 트랜잭션이 있으면 거기에 참여한다.
     *
     * @param actorMemberId 바꾼 팀원. 시스템이면 null
     * @param payload       변경 전후 등 근거. JSON으로 저장되므로 숫자 ID는 다시 읽을 때
     *                      Integer일 수도 Long일 수도 있다. 읽는 쪽은 Number로 받는다
     * @param at            방 기준 시각(데모 시간 이동 F-17을 따르는 값)
     */
    @Transactional
    public void record(long taskId, Long actorMemberId, TaskEventKind kind, Map<String, Object> payload,
            Instant at) {
        // ID가 IDENTITY라 save하는 순간 INSERT가 나간다. 앞서 바꾼 엔티티의 UPDATE를 먼저 보내 순서를 지킨다
        events.flush();
        events.save(TaskEvent.record(taskId, actorMemberId, kind, payload, at));
    }
}
