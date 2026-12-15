/*
 * 회의 안건 초안(BLOCKED_TASK)에 올릴 "막힌 업무" 한 건. FollowupService.currentBlockedTasks가 돌려준다.
 * 호출 주체: A 도메인의 회의 안건 초안 구현, 그리고 B의 meeting 도메인(#118)은 BlockedTaskPort 어댑터로 호출한다.
 * 외부 API 응답이 아니라 도메인 간 호출용 값이다. 답장은 팀 공개(TEAM) 메시지 본문만 담는다.
 */
package com.teamplemate.conversation.dto;

/**
 * @param taskId 막힌 업무 ID
 * @param title  업무 제목
 * @param reply  가장 최근 응답한 팀 공개 답장 본문
 */
public record BlockedTask(long taskId, String title, String reply) {
}
