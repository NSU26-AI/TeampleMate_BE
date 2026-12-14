/*
 * 팀원 한 명의 업무량(openapi Workload). MemberWorkloadService가 만들고 A093이 배열로 돌려준다.
 */
package com.teamplemate.conversation.dto;

/**
 * @param availableMinutes 셀 기간 안의 가용 시간(분). 시험 주간이면 절반
 * @param assignedMinutes  셀 기간의 업무량 몫(분)
 * @param examAdjusted     시험 주간이라 가용 시간을 절반으로 줄였는지
 */
public record WorkloadResponse(String memberId, int availableMinutes, int assignedMinutes, boolean examAdjusted) {
}
