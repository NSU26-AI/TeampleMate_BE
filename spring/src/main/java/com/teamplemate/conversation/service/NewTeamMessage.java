/*
 * 팀 메시지 한 건을 만들 때 필요한 값. MessageService.postTeam의 입력이다.
 */
package com.teamplemate.conversation.service;

import com.teamplemate.conversation.entity.MessageKind;
import com.teamplemate.conversation.entity.SenderKind;

/**
 * @param senderMemberId 팀원이 보낸 것이 아니면 null
 * @param replyToId      답장이 아니면 null. 있으면 같은 방의 팀 메시지여야 한다
 * @param agentRunId     에이전트 실행에서 나온 것이 아니면 null
 * @param voteId         투표 카드가 아니면 null
 */
public record NewTeamMessage(long roomId, SenderKind sender, Long senderMemberId, MessageKind kind, String body,
        Long replyToId, Long agentRunId, Long voteId) {
}
