/* 업무 변경 근거 한 건의 응답(openapi TaskEvent). 저장한 payload는 내보내지 않고 요약 문장만 준다. */
package com.teamplemate.task.dto;

import com.teamplemate.task.entity.TaskEvent;
import java.time.Instant;

/** 시스템이 바꾼 기록은 actorMemberId가 null이다. */
public record TaskEventResponse(String id, String kind, String actorMemberId, Instant occurredAt, String summary) {

    public static TaskEventResponse of(TaskEvent event, String summary) {
        Long actor = event.getActorMemberId();
        return new TaskEventResponse(String.valueOf(event.getId()), event.getKind().name(),
                actor == null ? null : String.valueOf(actor), event.getOccurredAt(), summary);
    }
}
