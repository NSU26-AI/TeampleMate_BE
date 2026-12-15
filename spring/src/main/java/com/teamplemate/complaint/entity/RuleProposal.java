/*
 * 팀에 올릴 규칙 제안(ERD rule_proposals). complaint 도메인의 서비스가 만들고 바꾼다.
 * 검토와 승인은 contentHash가 가리키는 내용에 대한 것이다. 내용은 rewrite로만 바꿀 수 있고,
 * 바꾸면 version과 해시가 달라져 다시 검토를 받아야 한다(ERD 4절).
 *
 * 상태: DRAFT -> REVIEW_PASSED / REVIEW_FAILED(-> rewrite로 DRAFT) / HELD
 *       DRAFT는 그 초안을 쓴 실행만 rewrite로 다시 쓸 수 있고, 그 실행이 끝난 뒤에는 새 실행도 다시 쓸 수 있다
 *       (검토가 실패해 결과 없이 남은 경우. 배치가 새 실행을 만든다, 이슈 #73)
 *       REVIEW_PASSED -> AWAITING_APPROVAL -> APPROVED / REJECTED / EXPIRED, APPROVED -> PUBLISHED
 */
package com.teamplemate.complaint.entity;

import com.teamplemate.shared.entity.BaseEntity;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "rule_proposals")
public class RuleProposal extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long roomId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20, updatable = false)
    private ProposalSource source;

    // 데이터 패턴 제안은 null
    @Column(updatable = false)
    private Long complaintId;

    // 지금 버전의 초안을 쓴 실행
    @Column(nullable = false)
    private long agentRunId;

    @Column(nullable = false)
    private int version;

    @Column(nullable = false, columnDefinition = "text")
    private String text;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    private List<String> options;

    // DB 타입이 char(64)라 CHAR로 알려 줘야 스키마 검증(ddl-auto=validate)을 통과한다
    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(nullable = false, length = 64)
    private String contentHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private ProposalStatus status;

    // JSON 문자열을 그대로 jsonb 컬럼에 저장한다
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    private String evidenceSnapshot;

    private Long publishedVoteId;

    // 지금 버전의 초안을 쓴 방 시각. 멈춘 데이터 패턴 초안을 가려내는 기준이다
    private Instant draftedAt;

    // 검토를 통과한 방 시각. 데이터 패턴 제안의 게시 배치 기준이다(A104)
    private Instant passedAt;

    // PUBLISHED나 HELD로 끝난 방 시각. 그 밖에는 null
    private Instant closedAt;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected RuleProposal() {
    }

    /**
     * 첫 번째 초안(version 1, DRAFT)을 만든다.
     *
     * @param complaintId  COMPLAINT이면 필수, DATA_PATTERN이면 null
     * @param options      투표 선택지
     * @param evidenceJson 집계 근거(JSON). 고충 원문을 넣지 않는다
     * @throws IllegalArgumentException 출처와 complaintId가 맞지 않으면
     */
    public static RuleProposal draft(long roomId, ProposalSource source, Long complaintId, long agentRunId,
            String text, List<String> options, String evidenceJson) {
        if ((source == ProposalSource.COMPLAINT) != (complaintId != null)) {
            throw new IllegalArgumentException("고충에서 나온 제안에만 complaintId가 있어야 합니다");
        }
        RuleProposal proposal = new RuleProposal();
        proposal.roomId = roomId;
        proposal.source = source;
        proposal.complaintId = complaintId;
        proposal.version = 1;
        proposal.write(agentRunId, text, options, evidenceJson);
        return proposal;
    }

    /**
     * 이 실행이 초안을 다시 쓸 수 있는지. 검토에 실패한(REVIEW_FAILED) 초안은 어느 실행이든 된다.
     * 검토 전(DRAFT) 초안은 그 초안을 쓴 실행만 되고, 그 실행이 끝났으면 다른 실행도 된다.
     * 검토(A107)가 일시 장애로 실패하면 DRAFT로 남는데, 아무도 다시 쓰지 못하면 고충이 REVIEWING에 멈추기
     * 때문이다. 처음 실행이 아직 도는 중이면 두 실행이 같은 초안을 덮어쓸 수 있어 막는다.
     * 검토를 통과한 뒤에는 누구도 못 쓴다(ERD 4절).
     *
     * @param runId       다시 쓰려는 실행
     * @param writerEnded 지금 버전을 쓴 실행이 끝났는지(SUCCEEDED, FAILED, LIMITED). 서비스가 확인해 넘긴다
     */
    public boolean canRewrite(long runId, boolean writerEnded) {
        return status == ProposalStatus.REVIEW_FAILED
                || (status == ProposalStatus.DRAFT && (agentRunId == runId || writerEnded));
    }

    /**
     * 초안을 다시 쓴다. version이 1 늘고 DRAFT가 되어, 예전 version의 검토 결과는 더 이상 저장되지 않는다.
     * 인자의 뜻은 canRewrite와 같다.
     *
     * @throws ApiException INVALID_STATE(canRewrite가 false)
     */
    public void rewrite(long agentRunId, boolean writerEnded, String text, List<String> options,
            String evidenceJson) {
        if (!canRewrite(agentRunId, writerEnded)) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        this.version++;
        write(agentRunId, text, options, evidenceJson);
    }

    // 내용을 쓰는 유일한 곳. 내용과 해시가 항상 함께 바뀐다
    private void write(long agentRunId, String text, List<String> options, String evidenceJson) {
        this.agentRunId = agentRunId;
        this.text = text;
        this.options = new ArrayList<>(options);
        this.evidenceSnapshot = evidenceJson;
        this.contentHash = hash(source, text, options, evidenceJson);
        this.status = ProposalStatus.DRAFT;
    }

    /**
     * 지금 버전을 쓴 방 시각을 남긴다. draft, rewrite 바로 뒤에 부른다.
     *
     * @param at 방의 현재 시각(RoomClockPort)
     */
    public void drafted(Instant at) {
        this.draftedAt = at;
    }

    /**
     * 검토 통과를 기록한다. DRAFT에서만 된다.
     *
     * @param at 방의 현재 시각(RoomClockPort)
     */
    public void markPassed(Instant at) {
        move(ProposalStatus.DRAFT, ProposalStatus.REVIEW_PASSED);
        this.passedAt = at;
    }

    /**
     * 검토 실패를 기록한다. DRAFT에서만 된다.
     *
     * @param last 재작성 기회를 다 쓴 마지막 실패면 true. 그러면 HELD로 끝난다
     */
    public void markFailed(boolean last) {
        move(ProposalStatus.DRAFT, last ? ProposalStatus.HELD : ProposalStatus.REVIEW_FAILED);
    }

    /** 검토를 통과한 초안의 게시 동의를 제보자에게 구한다. */
    public void awaitApproval() {
        move(ProposalStatus.REVIEW_PASSED, ProposalStatus.AWAITING_APPROVAL);
    }

    /** 제보자가 게시에 동의했다. */
    public void approve() {
        move(ProposalStatus.AWAITING_APPROVAL, ProposalStatus.APPROVED);
    }

    /** 제보자가 게시를 거절했다. */
    public void reject() {
        move(ProposalStatus.AWAITING_APPROVAL, ProposalStatus.REJECTED);
    }

    /** 24시간 안에 답이 없어 게시하지 않고 끝낸다. */
    public void expire() {
        move(ProposalStatus.AWAITING_APPROVAL, ProposalStatus.EXPIRED);
    }

    /**
     * 투표로 게시했다. 고충에서 나온 제안은 제보자 승인(APPROVED)이 있어야 하고,
     * 데이터 패턴 제안은 검토 통과(REVIEW_PASSED)만으로도 게시한다(ERD 4절, PRD 게시 규칙).
     *
     * @param voteId 만든 투표의 ID(A 도메인)
     */
    public void publish(long voteId) {
        boolean dataPatternPassed = source == ProposalSource.DATA_PATTERN && status == ProposalStatus.REVIEW_PASSED;
        if (!dataPatternPassed) {
            require(ProposalStatus.APPROVED);
        }
        this.status = ProposalStatus.PUBLISHED;
        this.publishedVoteId = voteId;
    }

    /**
     * 게시(PUBLISHED)나 보류(HELD)로 끝난 방 시각을 남긴다. publish, markFailed(true) 바로 뒤에 부른다.
     *
     * @param at 방의 현재 시각(RoomClockPort)
     */
    public void close(Instant at) {
        if (status != ProposalStatus.PUBLISHED && status != ProposalStatus.HELD) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        this.closedAt = at;
    }

    private void move(ProposalStatus from, ProposalStatus to) {
        require(from);
        this.status = to;
    }

    private void require(ProposalStatus expected) {
        if (status != expected) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
    }

    // 출처, 문구, 선택지, 근거의 SHA-256. 각 값 앞에 길이를 붙여, 경계를 옮긴 다른 내용이 같은 입력이 되지 않게 한다
    private static String hash(ProposalSource source, String text, List<String> options, String evidenceJson) {
        StringBuilder input = new StringBuilder();
        append(input, source.name());
        append(input, text);
        input.append(options.size()).append(';');
        options.forEach(option -> append(input, option));
        append(input, evidenceJson);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(input.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // 모든 Java 실행 환경이 SHA-256을 제공하므로 일어나지 않는다
            throw new IllegalStateException(e);
        }
    }

    private static void append(StringBuilder input, String value) {
        input.append(value.length()).append(':').append(value);
    }

    public long getRoomId() {
        return roomId;
    }

    public ProposalSource getSource() {
        return source;
    }

    public Long getComplaintId() {
        return complaintId;
    }

    public long getAgentRunId() {
        return agentRunId;
    }

    public int getVersion() {
        return version;
    }

    public String getText() {
        return text;
    }

    public List<String> getOptions() {
        return List.copyOf(options);
    }

    public String getContentHash() {
        return contentHash;
    }

    public ProposalStatus getStatus() {
        return status;
    }

    public String getEvidenceSnapshot() {
        return evidenceSnapshot;
    }

    public Instant getDraftedAt() {
        return draftedAt;
    }

    public Instant getPassedAt() {
        return passedAt;
    }

    public Long getPublishedVoteId() {
        return publishedVoteId;
    }
}
