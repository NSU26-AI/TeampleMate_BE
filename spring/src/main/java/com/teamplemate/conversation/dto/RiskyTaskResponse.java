/*
 * 위험한 할 일 한 건(openapi RiskyTask). RiskyTaskService가 만들고 A091이 배열로 돌려준다.
 */
package com.teamplemate.conversation.dto;

import java.time.Instant;
import java.util.List;

/**
 * @param riskScore        TaskRiskPolicy가 계산한 점수
 * @param reasons          점수를 더한 이유
 * @param assigneeMemberId 담당자가 없으면 null
 */
public record RiskyTaskResponse(String taskId, int riskScore, List<String> reasons, String assigneeMemberId,
        Instant dueAt) {
}
