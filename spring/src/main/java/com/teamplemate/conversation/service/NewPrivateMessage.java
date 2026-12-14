/*
 * 1:1 메시지 한 건을 만들 때 필요한 값. MessageService.postPrivate의 입력이다.
 */
package com.teamplemate.conversation.service;

import com.teamplemate.conversation.entity.MessageKind;
import com.teamplemate.conversation.entity.SenderKind;

/**
 * @param ownerMemberId 이 1:1 대화의 주인. 팀원이 보낸 메시지면 보낸 사람이기도 하다
 * @param replyToId     답장이 아니면 null. 있으면 같은 방, 같은 주인의 1:1 메시지여야 한다
 * @param agentRunId    에이전트 실행에서 나온 것이 아니면 null
 * @param approvalId    승인 카드가 아니면 null
 */
public record NewPrivateMessage(long roomId, long ownerMemberId, SenderKind sender, MessageKind kind, String body,
        Long replyToId, Long agentRunId, Long approvalId) {
}
