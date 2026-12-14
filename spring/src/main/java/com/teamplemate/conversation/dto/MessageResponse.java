/*
 * 팀에게 보여 주는 메시지(openapi Message). A070과 A099가 돌려준다.
 * visibility, privateMemberId, agentRunId 같은 내부 값은 담지 않는다(CLAUDE.md 6절).
 */
package com.teamplemate.conversation.dto;

import com.teamplemate.conversation.entity.Message;
import java.time.Instant;

/**
 * ID와 순번은 문자열이다. 없는 값은 null로 나간다.
 *
 * @param traceAvailable 이 메시지의 판단 기록을 팀이 볼 수 있는지
 */
public record MessageResponse(String id, String roomId, String sequence, String senderKind, String senderMemberId,
        String kind, String body, Instant createdAt, String voteId, String assignmentOfferId, String approvalId,
        boolean traceAvailable) {

    public static MessageResponse of(Message m, boolean traceAvailable) {
        return new MessageResponse(text(m.getId()), text(m.getRoomId()), text(m.getSequence()),
                m.getSenderKind().name(), text(m.getSenderMemberId()), m.getKind().name(), m.getBody(),
                m.getCreatedAt(), text(m.getVoteId()), text(m.getAssignmentOfferId()), text(m.getApprovalId()),
                traceAvailable);
    }

    // MVC가 DEBUG 로그에 찍는다. 본문(1:1 대화의 고충 원문일 수 있다)과 보낸 사람을 뺀다(CLAUDE.md 7절)
    @Override
    public String toString() {
        return "MessageResponse[id=" + id + ", roomId=" + roomId + ", kind=" + kind + "]";
    }

    private static String text(Long value) {
        return value == null ? null : String.valueOf(value);
    }
}
