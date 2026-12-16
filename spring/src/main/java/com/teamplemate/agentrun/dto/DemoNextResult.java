/*
 * POST /api/v1/rooms/{roomId}/demo/next 응답(이슈 #149, openapi에 없는 신규 응답).
 *
 * @param roomNow      이동 뒤 방의 시각(UTC offset의 ISO 8601). 건너뛸 상황이 없으면 이동 전 그대로다
 * @param triggerCount 실행한 트리거 수 = 정기 점검 실행 수 + 고충 배치 처리 횟수. 이동하지 않으면 0
 * @param runIds       만든 정기 점검 실행 ID(문자열 직렬화한 BIGINT), 시간순
 * @param eventKind    VOTE_CLOSE, TASK_DUE_SOON, TASK_OVERDUE, SCHEDULED_CHECK 중 하나. 건너뛸 상황이 없으면 null.
 *                     고충 관련 예정은 어떤 경우에도 SCHEDULED_CHECK로만 나온다(익명성)
 */
package com.teamplemate.agentrun.dto;

import java.time.OffsetDateTime;
import java.util.List;

public record DemoNextResult(OffsetDateTime roomNow, int triggerCount, List<String> runIds, String eventKind) {
}
