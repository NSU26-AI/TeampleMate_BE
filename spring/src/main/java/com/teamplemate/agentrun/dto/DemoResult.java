/*
 * A089 응답 DemoResult(openapi: roomNow, triggerCount, runIds).
 *
 * @param roomNow      이동 뒤 방의 시각(UTC offset의 ISO 8601)
 * @param triggerCount 실행한 트리거 수 = 정기 점검 실행 수 + 고충 배치 처리 횟수
 * @param runIds       만든 정기 점검 실행 ID(문자열 직렬화한 BIGINT), 시간순
 */
package com.teamplemate.agentrun.dto;

import java.time.OffsetDateTime;
import java.util.List;

public record DemoResult(OffsetDateTime roomNow, int triggerCount, List<String> runIds) {
}
