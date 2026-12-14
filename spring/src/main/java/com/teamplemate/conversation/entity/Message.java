/*
 * 팀 대화와 1:1 대화의 메시지 한 건(ERD messages). conversation 도메인의 서비스가 만든다.
 * "PRIVATE이면 소유자 필수, TEAM이면 없음"은 DB의 CHECK가 함께 지킨다.
 * 다른 Aggregate(실행, 투표, 담당 제안, 승인)는 ID로만 가리킨다.
 */
package com.teamplemate.conversation.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;

@Entity
@Table(name = "messages")
public class Message extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long roomId;

    // 정렬 순번. TEAM은 방 안에서, PRIVATE은 (방, 주인) 안에서 센다. 번호는 서비스가 매긴다
    @Column(nullable = false, updatable = false)
    private long sequence;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20, updatable = false)
    private Visibility visibility;

    @Column(updatable = false)
    private Long privateMemberId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20, updatable = false)
    private SenderKind senderKind;

    @Column(updatable = false)
    private Long senderMemberId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30, updatable = false)
    private MessageKind kind;

    @Column(nullable = false, columnDefinition = "text", updatable = false)
    private String body;

    @Column(updatable = false)
    private Long replyToId;

    @Column(updatable = false)
    private Long agentRunId;

    @Column(updatable = false)
    private Long voteId;

    // 담당 제안 카드 ID를 채우는 팩토리는 그 카드를 보내는 작업에서 추가한다
    @Column(updatable = false)
    private Long assignmentOfferId;

    @Column(updatable = false)
    private Long approvalId;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected Message() {
    }

    /**
     * 팀 전체가 보는 메시지(TEAM)를 만든다.
     *
     * @param senderMemberId 에이전트·시스템이 보내면 null
     * @param replyToId      답장이 아니면 null
     * @param agentRunId     에이전트 실행에서 나온 메시지가 아니면 null
     * @param voteId         투표 카드가 아니면 null
     * @throws IllegalArgumentException 1:1 전용 종류(APPROVAL_CARD, PRIVATE_REPLY)이거나,
     *                                  팀원이 아닌 발신자에 senderMemberId가 있으면
     */
    public static Message team(long roomId, long sequence, SenderKind sender, Long senderMemberId,
            MessageKind kind, String body, Long replyToId, Long agentRunId, Long voteId) {
        // 승인 카드와 1:1 답변이 팀에 보이면 고충 제보자가 드러날 수 있다(CLAUDE.md 7절)
        if (kind == MessageKind.APPROVAL_CARD || kind == MessageKind.PRIVATE_REPLY) {
            throw new IllegalArgumentException("팀 메시지로 만들 수 없는 종류입니다: " + kind);
        }
        // 에이전트·시스템이 팀원의 이름으로 말한 것처럼 저장되지 않게 한다
        if (sender != SenderKind.MEMBER && senderMemberId != null) {
            throw new IllegalArgumentException("팀원이 아닌 발신자에는 senderMemberId가 없어야 합니다");
        }
        Message message = new Message();
        message.roomId = roomId;
        message.sequence = sequence;
        message.visibility = Visibility.TEAM;
        message.senderKind = sender;
        message.senderMemberId = senderMemberId;
        message.kind = kind;
        message.body = body;
        message.replyToId = replyToId;
        message.agentRunId = agentRunId;
        message.voteId = voteId;
        return message;
    }

    /**
     * 한 사람만 보는 1:1 메시지(PRIVATE)를 만든다.
     *
     * @param ownerMemberId 1:1 대화의 주인. 팀원이 보낸 메시지면 senderMemberId도 이 값이다
     * @param replyToId     답장이 아니면 null
     * @param agentRunId    에이전트 실행에서 나온 메시지가 아니면 null
     * @param approvalId    승인 카드가 아니면 null
     */
    public static Message privateOf(long roomId, long sequence, long ownerMemberId, SenderKind sender,
            MessageKind kind, String body, Long replyToId, Long agentRunId, Long approvalId) {
        Message message = new Message();
        message.roomId = roomId;
        message.sequence = sequence;
        message.visibility = Visibility.PRIVATE;
        message.privateMemberId = ownerMemberId;
        message.senderKind = sender;
        // 1:1 대화에서 팀원 발신자는 주인뿐이다. 에이전트·시스템 발신은 null
        message.senderMemberId = sender == SenderKind.MEMBER ? ownerMemberId : null;
        message.kind = kind;
        message.body = body;
        message.replyToId = replyToId;
        message.agentRunId = agentRunId;
        message.approvalId = approvalId;
        return message;
    }

    public long getRoomId() {
        return roomId;
    }

    public long getSequence() {
        return sequence;
    }

    public Visibility getVisibility() {
        return visibility;
    }

    public Long getPrivateMemberId() {
        return privateMemberId;
    }

    public SenderKind getSenderKind() {
        return senderKind;
    }

    public Long getSenderMemberId() {
        return senderMemberId;
    }

    public MessageKind getKind() {
        return kind;
    }

    public String getBody() {
        return body;
    }

    public Long getReplyToId() {
        return replyToId;
    }

    public Long getAgentRunId() {
        return agentRunId;
    }

    public Long getVoteId() {
        return voteId;
    }

    public Long getAssignmentOfferId() {
        return assignmentOfferId;
    }

    public Long getApprovalId() {
        return approvalId;
    }
}
