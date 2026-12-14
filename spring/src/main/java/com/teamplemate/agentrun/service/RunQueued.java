/*
 * "실행이 QUEUED로 만들어졌다"는 도메인 이벤트(이슈 #34).
 * 누가 내나: AgentRunService.start/startPrivate가 실행을 새로 만들었을 때만 낸다.
 * 누가 받나: RunQueuedListener가 커밋 뒤(AFTER_COMMIT)에 받아 비동기 워커를 부른다.
 * ID만 담는다. 커밋 뒤에 워커가 DB에서 다시 읽으므로 엔티티를 싣지 않는다.
 */
package com.teamplemate.agentrun.service;

public record RunQueued(long runId) {
}
