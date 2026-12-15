/*
 * 고충 처리 테이블 4개(V202612142200__b_complaint_tables.sql)와 엔티티, 1:1 메시지·비공개 실행 기반을 고정하는 통합 테스트.
 * 막으려는 문제: 한 고충에서 제안이 두 개 생기거나 같은 투표가 두 번 게시되는 것, 검토를 다시 받지 않고 문구를
 * 바꾸는 것, 승인 없이 고충 제안이 게시 상태가 되는 것, 1:1 메시지 알림이 팀 전체로 나가는 것,
 * 비공개 실행의 권한이 다른 방이나 끝난 실행에서도 통하는 것(ERD 3·4절, CLAUDE.md 7절, 이슈 #30 Task 1).
 *
 * 테스트는 세 묶음이다.
 *  1) DB 제약: 엔티티를 거치지 않고 SQL로 직접 넣는다. DB가 스스로 막는지 확인해야 하기 때문이다.
 *  2) 엔티티: 팩토리·전이 메서드를 부른다. 저장 결과는 SQL로 읽는다.
 *  3) 서비스: MessageService.postPrivate, AgentRunService의 startPrivate/requireRun/interrupt.
 *
 * 컨테이너 DB는 테스트끼리 함께 쓰므로 테스트마다 새 방 ID를 써서 UNIQUE가 서로 부딪히지 않게 한다.
 * 방과 팀원 ID는 A 도메인 소유라 FK가 없어 아무 숫자나 쓴다. 내용은 모두 지어낸 문장이다(실제 고충을 넣지 않는다).
 */
package com.teamplemate.complaint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.entity.RunVisibility;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.complaint.entity.Complaint;
import com.teamplemate.complaint.entity.ComplaintCategory;
import com.teamplemate.complaint.entity.ComplaintStatus;
import com.teamplemate.complaint.entity.ProposalSource;
import com.teamplemate.complaint.entity.ProposalStatus;
import com.teamplemate.complaint.entity.RuleProposal;
import com.teamplemate.complaint.repository.ComplaintRepository;
import com.teamplemate.complaint.repository.RuleProposalRepository;
import com.teamplemate.conversation.entity.Message;
import com.teamplemate.conversation.entity.MessageKind;
import com.teamplemate.conversation.entity.SenderKind;
import com.teamplemate.conversation.port.FakePushPort;
import com.teamplemate.conversation.service.MessageService;
import com.teamplemate.conversation.service.NewPrivateMessage;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class ComplaintSchemaTest {

    /** 테스트마다 다른 방 ID. 다른 테스트 클래스의 번호와 겹치지 않게 큰 값에서 시작한다. */
    private static final AtomicLong ROOM_IDS = new AtomicLong(30_000);
    private static final long REPORTER_ID = 10L;
    private static final long OTHER_MEMBER_ID = 11L;
    /** 어떤 테이블에도 없는 ID. FK 위반과 "없는 실행"을 확인할 때 쓴다. */
    private static final long MISSING_ID = Long.MAX_VALUE;
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");

    private static final String TEXT = "회의에 늦으면 시작 전에 알립니다.";
    private static final List<String> OPTIONS = List.of("찬성", "반대");
    private static final String EVIDENCE = "{\"lateCount\": 3}";

    private final JdbcTemplate jdbc;
    private final ComplaintRepository complaints;
    private final RuleProposalRepository proposals;
    private final MessageService messageService;
    private final AgentRunService agentRuns;
    private final FakePushPort push;
    private final TransactionTemplate transaction;

    @Autowired
    ComplaintSchemaTest(JdbcTemplate jdbc, ComplaintRepository complaints, RuleProposalRepository proposals,
            MessageService messageService, AgentRunService agentRuns, FakePushPort push,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.complaints = complaints;
        this.proposals = proposals;
        this.messageService = messageService;
        this.agentRuns = agentRuns;
        this.push = push;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    // 컨텍스트를 함께 쓰므로 앞 테스트의 알림 기록을 지운다
    @BeforeEach
    void clearFakes() {
        push.clear();
    }

    // ================================================================ 1) DB 제약

    @Test
    @DisplayName("한 제안을 두 고충이 가리킬 수 없다(complaints.rule_proposal_id UNIQUE)")
    void ruleProposalIsLinkedToOneComplaint() {
        long roomId = newRoom();
        long proposalId = insertProposal(roomId, null);
        long first = insertComplaint(roomId);
        long second = insertComplaint(roomId);
        link(first, proposalId);

        assertThatThrownBy(() -> link(second, proposalId)).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    @DisplayName("고충 하나에서 제안은 하나만 만들어진다(rule_proposals.complaint_id UNIQUE, NULL은 여러 개)")
    void oneProposalPerComplaint() {
        long roomId = newRoom();
        long complaintId = insertComplaint(roomId);
        insertProposal(roomId, complaintId);

        assertThatThrownBy(() -> insertProposal(roomId, complaintId)).isInstanceOf(DuplicateKeyException.class);
        // 데이터 패턴 제안은 고충이 없으므로 몇 개든 저장된다
        assertThatCode(() -> {
            insertProposal(roomId, null);
            insertProposal(roomId, null);
        }).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("투표 하나는 제안 하나에만 연결된다(published_vote_id UNIQUE)")
    void publishedVoteIsUnique() {
        long roomId = newRoom();
        long first = insertProposal(roomId, null);
        long second = insertProposal(roomId, null);
        // 다른 테스트와 겹치지 않는 투표 ID. 투표는 A 도메인이라 FK가 없다
        long voteId = roomId * 100;
        publishRow(first, voteId);

        assertThatThrownBy(() -> publishRow(second, voteId)).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    @DisplayName("검토 기록은 제안+버전+시도 번호마다 하나다(UNIQUE)")
    void reviewAttemptIsUnique() {
        long roomId = newRoom();
        long proposalId = insertProposal(roomId, null);
        insertReview(proposalId, 1, 0, newKey());

        assertThatThrownBy(() -> insertReview(proposalId, 1, 0, newKey()))
                .isInstanceOf(DuplicateKeyException.class);
        // 버전이나 시도 번호가 다르면 다른 검토다
        assertThatCode(() -> {
            insertReview(proposalId, 1, 1, newKey());
            insertReview(proposalId, 2, 0, newKey());
        }).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("같은 검토 실행 식별자는 두 번 저장할 수 없다(review_run_key UNIQUE)")
    void reviewRunKeyIsUnique() {
        long roomId = newRoom();
        long first = insertProposal(roomId, null);
        long second = insertProposal(roomId, null);
        String key = newKey();
        insertReview(first, 1, 0, key);

        assertThatThrownBy(() -> insertReview(second, 1, 0, key)).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    @DisplayName("승인 요청은 제안+버전마다 하나다(UNIQUE)")
    void approvalIsUniquePerVersion() {
        long proposalId = insertProposal(newRoom(), null);
        insertApproval(proposalId, 1);

        assertThatThrownBy(() -> insertApproval(proposalId, 1)).isInstanceOf(DuplicateKeyException.class);
        assertThatCode(() -> insertApproval(proposalId, 2)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("상태값은 CHECK: 고충의 category(NULL 허용)와 status")
    void complaintValuesAreChecked() {
        long id = insertComplaint(newRoom());

        assertThat(row("complaints", id)).containsEntry("category", null);
        for (String category : new String[] {
                "ATTENDANCE", "DELAY", "WORKLOAD", "NO_RESPONSE", "UNVERIFIABLE"}) {
            assertThatCode(() -> update("complaints", "category", category, id)).doesNotThrowAnyException();
        }
        for (String status : new String[] {"RECEIVED", "VERIFIED", "UNVERIFIED", "REVIEWING",
                "AWAITING_APPROVAL", "APPROVED", "REJECTED", "EXPIRED", "PUBLISHED", "RESOLVED"}) {
            assertThatCode(() -> update("complaints", "status", status, id)).doesNotThrowAnyException();
        }
        // UNCLASSIFIED는 응답에서만 쓰는 값이라 DB에는 저장하지 않는다
        assertCheckViolation(() -> update("complaints", "category", "UNCLASSIFIED", id));
        assertCheckViolation(() -> update("complaints", "status", "DONE", id));
    }

    @Test
    @DisplayName("상태값은 CHECK: 제안의 source와 status, 승인의 status")
    void proposalAndApprovalValuesAreChecked() {
        long proposalId = insertProposal(newRoom(), null);
        long approvalId = insertApproval(proposalId, 1);

        for (String source : new String[] {"COMPLAINT", "DATA_PATTERN"}) {
            assertThatCode(() -> update("rule_proposals", "source", source, proposalId))
                    .doesNotThrowAnyException();
        }
        for (String status : new String[] {"DRAFT", "REVIEW_FAILED", "REVIEW_PASSED", "AWAITING_APPROVAL",
                "APPROVED", "REJECTED", "EXPIRED", "PUBLISHED", "HELD"}) {
            assertThatCode(() -> update("rule_proposals", "status", status, proposalId))
                    .doesNotThrowAnyException();
        }
        for (String status : new String[] {"PENDING", "APPROVED", "REJECTED", "EXPIRED"}) {
            assertThatCode(() -> update("proposal_approvals", "status", status, approvalId))
                    .doesNotThrowAnyException();
        }
        assertCheckViolation(() -> update("rule_proposals", "source", "MANUAL", proposalId));
        assertCheckViolation(() -> update("rule_proposals", "status", "OPEN", proposalId));
        assertCheckViolation(() -> update("proposal_approvals", "status", "DONE", approvalId));
    }

    @Test
    @DisplayName("고충·검토·승인은 있는 메시지와 제안만 가리킨다(FK)")
    void complaintReferencesAreForeignKeys() {
        long roomId = newRoom();
        long complaintId = insertComplaint(roomId);

        assertForeignKeyViolation(() -> update("complaints", "source_message_id", MISSING_ID, complaintId));
        assertForeignKeyViolation(() -> link(complaintId, MISSING_ID));
        assertForeignKeyViolation(() -> insertProposal(roomId, MISSING_ID));
        assertForeignKeyViolation(() -> insertReview(MISSING_ID, 1, 0, newKey()));
        assertForeignKeyViolation(() -> insertApproval(MISSING_ID, 1));
    }

    @Test
    @DisplayName("1:1 메시지의 approval_id는 있는 승인만 가리킨다(FK)")
    void messageApprovalIsForeignKey() {
        long roomId = newRoom();
        long messageId = insertPrivateMessage(roomId, REPORTER_ID);
        long approvalId = insertApproval(insertProposal(roomId, null), 1);

        assertForeignKeyViolation(() -> update("messages", "approval_id", MISSING_ID, messageId));
        assertThatCode(() -> update("messages", "approval_id", approvalId, messageId)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("agent_runs는 PRIVATE이면 소유자가 있고 TEAM이면 없어야 한다(CHECK)")
    void agentRunOwnerMatchesVisibility() {
        long roomId = newRoom();

        assertCheckViolation(() -> insertRun(roomId, "PRIVATE", null));
        assertCheckViolation(() -> insertRun(roomId, "TEAM", REPORTER_ID));
        assertThatCode(() -> {
            insertRun(roomId, "PRIVATE", REPORTER_ID);
            insertRun(roomId, "TEAM", null);
        }).doesNotThrowAnyException();
    }

    // ================================================================ 2) 고충 엔티티

    @Test
    @DisplayName("접수한 고충은 RECEIVED이고 분류 전이라 category가 없으며, 분류하면 유형과 요약이 저장된다")
    void complaintReceiveAndClassify() {
        long roomId = newRoom();
        long messageId = insertPrivateMessage(roomId, REPORTER_ID);

        Complaint complaint = complaints.saveAndFlush(Complaint.receive(roomId, REPORTER_ID, messageId));
        long id = complaint.getId();
        assertThat(row("complaints", id))
                .containsEntry("room_id", roomId)
                .containsEntry("reporter_member_id", REPORTER_ID)
                .containsEntry("source_message_id", messageId)
                .containsEntry("status", "RECEIVED")
                .containsEntry("category", null)
                .containsEntry("summary", null)
                .containsEntry("rule_proposal_id", null);

        complaint.classify(ComplaintCategory.ATTENDANCE, "회의 지각에 대한 고충");
        complaints.saveAndFlush(complaint);
        assertThat(row("complaints", id))
                .containsEntry("status", "RECEIVED")
                .containsEntry("category", "ATTENDANCE")
                .containsEntry("summary", "회의 지각에 대한 고충");
    }

    @Test
    @DisplayName("근거 미확인은 재확인 시각을, 검토 시작은 제안 ID와 확인한 기록을 저장한다")
    void complaintStoresCheckTimeAndVerification() {
        long roomId = newRoom();
        long proposalId = insertProposal(roomId, null);
        Complaint complaint = complaints.saveAndFlush(
                Complaint.receive(roomId, REPORTER_ID, insertPrivateMessage(roomId, REPORTER_ID)));
        long id = complaint.getId();

        complaint.markUnverified(NOW.plusSeconds(3600));
        complaint = complaints.saveAndFlush(complaint);
        assertThat(row("complaints", id)).containsEntry("status", "UNVERIFIED");
        assertThat(jdbc.queryForObject("select next_check_at from complaints where id = ?",
                OffsetDateTime.class, id).toInstant()).isEqualTo(NOW.plusSeconds(3600));

        complaint.startReview(proposalId, EVIDENCE);
        complaints.saveAndFlush(complaint);
        assertThat(row("complaints", id))
                .containsEntry("status", "REVIEWING")
                .containsEntry("rule_proposal_id", proposalId);
        assertThat(jsonEquals("complaints", "verification_snapshot", EVIDENCE, id)).isTrue();
    }

    @Test
    @DisplayName("근거 미확인(markUnverified)은 RECEIVED, UNVERIFIED, REVIEWING(재작성 때 근거 소실)에서만 된다")
    void complaintMarkUnverifiedTransition() {
        assertComplaintTransition(complaint -> complaint.markUnverified(NOW), ComplaintStatus.UNVERIFIED,
                EnumSet.of(ComplaintStatus.RECEIVED, ComplaintStatus.UNVERIFIED, ComplaintStatus.REVIEWING),
                Set.of());
    }

    @Test
    @DisplayName("검토 시작(startReview)은 RECEIVED, UNVERIFIED, REVIEWING에서만 된다")
    void complaintStartReviewTransition() {
        assertComplaintTransition(complaint -> complaint.startReview(1L, EVIDENCE), ComplaintStatus.REVIEWING,
                EnumSet.of(ComplaintStatus.RECEIVED, ComplaintStatus.UNVERIFIED, ComplaintStatus.REVIEWING),
                Set.of());
    }

    @Test
    @DisplayName("승인 대기(awaitApproval)는 REVIEWING에서만 된다")
    void complaintAwaitApprovalTransition() {
        assertComplaintTransition(Complaint::awaitApproval, ComplaintStatus.AWAITING_APPROVAL,
                EnumSet.of(ComplaintStatus.REVIEWING), Set.of());
    }

    @Test
    @DisplayName("승인, 거절, 만료는 AWAITING_APPROVAL에서만 된다")
    void complaintDecisionTransitions() {
        Set<ComplaintStatus> awaiting = EnumSet.of(ComplaintStatus.AWAITING_APPROVAL);

        assertComplaintTransition(Complaint::approve, ComplaintStatus.APPROVED, awaiting, Set.of());
        assertComplaintTransition(Complaint::reject, ComplaintStatus.REJECTED, awaiting, Set.of());
        assertComplaintTransition(Complaint::expire, ComplaintStatus.EXPIRED, awaiting, Set.of());
    }

    @Test
    @DisplayName("제보자 승인(APPROVED) 없이는 고충이 게시 상태가 될 수 없다")
    void complaintPublishTransition() {
        assertComplaintTransition(Complaint::publish, ComplaintStatus.PUBLISHED,
                EnumSet.of(ComplaintStatus.APPROVED), Set.of());
    }

    @Test
    @DisplayName("상담 안내 종결(resolve)은 RECEIVED에서 된다")
    void complaintResolveTransition() {
        // ERD 4절은 PUBLISHED → RESOLVED, UNVERIFIED의 심각한 사안 종결도 적고 있어 두 출발 상태는 판정하지 않는다
        assertComplaintTransition(Complaint::resolve, ComplaintStatus.RESOLVED,
                EnumSet.of(ComplaintStatus.RECEIVED),
                EnumSet.of(ComplaintStatus.PUBLISHED, ComplaintStatus.UNVERIFIED));
    }

    // ================================================================ 2) 제안 엔티티

    @Test
    @DisplayName("새 초안은 DRAFT이고 넘긴 값과 64자리 해시가 저장되며, 게시하면 투표 ID가 남는다")
    void proposalDraftAndPublishArePersisted() {
        long roomId = newRoom();
        long complaintId = insertComplaint(roomId);
        long runId = insertRun(roomId, "PRIVATE", REPORTER_ID);

        RuleProposal proposal = proposals.saveAndFlush(RuleProposal.draft(
                roomId, ProposalSource.COMPLAINT, complaintId, runId, TEXT, OPTIONS, EVIDENCE));
        long id = proposal.getId();
        assertThat(row("rule_proposals", id))
                .containsEntry("room_id", roomId)
                .containsEntry("source", "COMPLAINT")
                .containsEntry("complaint_id", complaintId)
                .containsEntry("agent_run_id", runId)
                .containsEntry("text", TEXT)
                .containsEntry("status", "DRAFT")
                .containsEntry("version", proposal.getVersion())
                .containsEntry("content_hash", proposal.getContentHash())
                .containsEntry("published_vote_id", null);
        assertThat(jsonEquals("rule_proposals", "options", "[\"찬성\", \"반대\"]", id)).isTrue();
        assertThat(jsonEquals("rule_proposals", "evidence_snapshot", EVIDENCE, id)).isTrue();

        proposal.markPassed(Instant.parse("2026-12-14T00:00:00Z"));
        proposal.awaitApproval();
        proposal.approve();
        long voteId = roomId * 100;
        proposal.publish(voteId);
        proposals.saveAndFlush(proposal);
        assertThat(row("rule_proposals", id))
                .containsEntry("status", "PUBLISHED")
                .containsEntry("published_vote_id", voteId);
    }

    @Test
    @DisplayName("contentHash는 SHA-256 16진수 64자이고, 같은 내용이면 같다")
    void contentHashIsStable() {
        String hash = draft(ProposalSource.COMPLAINT, TEXT, OPTIONS, EVIDENCE).getContentHash();

        assertThat(hash).matches("[0-9a-f]{64}");
        assertThat(draft(ProposalSource.COMPLAINT, TEXT, OPTIONS, EVIDENCE).getContentHash()).isEqualTo(hash);
    }

    @Test
    @DisplayName("출처, 문구, 선택지, 근거 중 하나라도 바뀌면 contentHash가 바뀐다")
    void contentHashChangesWithContent() {
        String hash = draft(ProposalSource.COMPLAINT, TEXT, OPTIONS, EVIDENCE).getContentHash();

        assertThat(List.of(
                draft(ProposalSource.DATA_PATTERN, TEXT, OPTIONS, EVIDENCE).getContentHash(),
                draft(ProposalSource.COMPLAINT, "마감 전날 진행 상황을 공유합니다.", OPTIONS, EVIDENCE)
                        .getContentHash(),
                draft(ProposalSource.COMPLAINT, TEXT, List.of("찬성", "반대", "보류"), EVIDENCE).getContentHash(),
                draft(ProposalSource.COMPLAINT, TEXT, OPTIONS, "{\"lateCount\": 4}").getContentHash()))
                .doesNotContain(hash)
                .doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("검토 실패 후 다시 쓰면 version이 1 늘고 해시가 바뀌며 DRAFT로 돌아간다")
    void rewriteBumpsVersionAndHash() {
        RuleProposal proposal = proposalIn(ProposalStatus.REVIEW_FAILED, ProposalSource.COMPLAINT);
        int version = proposal.getVersion();
        String hash = proposal.getContentHash();

        proposal.rewrite(2L, false, "회의에 늦을 것 같으면 미리 알립니다.", OPTIONS, EVIDENCE);

        assertThat(proposal.getVersion()).isEqualTo(version + 1);
        assertThat(proposal.getContentHash()).isNotEqualTo(hash);
        assertThat(proposal.getStatus()).isEqualTo(ProposalStatus.DRAFT);
    }

    @Test
    @DisplayName("다른 실행의 다시 쓰기(rewrite)는 REVIEW_FAILED에서만 되고, 거절되면 version과 해시가 그대로다")
    void rewriteOnlyAfterReviewFailure() {
        for (ProposalStatus from : EnumSet.complementOf(EnumSet.of(ProposalStatus.REVIEW_FAILED))) {
            RuleProposal proposal = proposalIn(from, ProposalSource.COMPLAINT);
            int version = proposal.getVersion();
            String hash = proposal.getContentHash();

            assertInvalidState(from, () -> proposal.rewrite(2L, false, "바꾼 문구", OPTIONS, EVIDENCE));

            assertThat(proposal.getStatus()).isEqualTo(from);
            assertThat(proposal.getVersion()).isEqualTo(version);
            assertThat(proposal.getContentHash()).isEqualTo(hash);
        }
    }

    // 검토가 일시 장애로 실패해 DRAFT로 남은 초안 때문에 고충이 멈추지 않게 한다
    @Test
    @DisplayName("DRAFT는 그 초안을 쓴 실행이 다시 쓸 수 있고, 통과한 뒤에는 못 쓴다")
    void sameRunRewritesDraft() {
        RuleProposal proposal = proposalIn(ProposalStatus.DRAFT, ProposalSource.COMPLAINT);

        proposal.rewrite(1L, false, "바꾼 문구", OPTIONS, EVIDENCE);

        assertThat(proposal.getVersion()).isEqualTo(2);
        assertThat(proposal.getStatus()).isEqualTo(ProposalStatus.DRAFT);
        proposal.markPassed(Instant.parse("2026-12-14T00:00:00Z"));
        assertInvalidState(ProposalStatus.REVIEW_PASSED, () -> proposal.rewrite(1L, false, "또 바꾼 문구", OPTIONS, EVIDENCE));
    }

    @Test
    @DisplayName("검토 결과는 DRAFT에서만 기록된다: 통과, 실패, 마지막 실패는 HELD")
    void proposalReviewTransitions() {
        Set<ProposalStatus> draft = EnumSet.of(ProposalStatus.DRAFT);

        assertProposalTransition(found -> found.markPassed(Instant.parse("2026-12-14T00:00:00Z")), ProposalStatus.REVIEW_PASSED, draft);
        assertProposalTransition(proposal -> proposal.markFailed(false), ProposalStatus.REVIEW_FAILED, draft);
        assertProposalTransition(proposal -> proposal.markFailed(true), ProposalStatus.HELD, draft);
    }

    @Test
    @DisplayName("승인 대기는 검토를 통과한(REVIEW_PASSED) 제안만 된다")
    void proposalAwaitApprovalTransition() {
        assertProposalTransition(RuleProposal::awaitApproval, ProposalStatus.AWAITING_APPROVAL,
                EnumSet.of(ProposalStatus.REVIEW_PASSED));
    }

    @Test
    @DisplayName("제안의 승인, 거절, 만료는 AWAITING_APPROVAL에서만 된다")
    void proposalDecisionTransitions() {
        Set<ProposalStatus> awaiting = EnumSet.of(ProposalStatus.AWAITING_APPROVAL);

        assertProposalTransition(RuleProposal::approve, ProposalStatus.APPROVED, awaiting);
        assertProposalTransition(RuleProposal::reject, ProposalStatus.REJECTED, awaiting);
        assertProposalTransition(RuleProposal::expire, ProposalStatus.EXPIRED, awaiting);
    }

    @Test
    @DisplayName("고충에서 나온 제안은 제보자 승인(APPROVED) 뒤에만 게시된다")
    void complaintProposalPublishNeedsApproval() {
        assertProposalTransition(proposal -> proposal.publish(1L), ProposalStatus.PUBLISHED,
                EnumSet.of(ProposalStatus.APPROVED));
    }

    @Test
    @DisplayName("데이터 패턴 제안은 검토를 통과하면 승인 없이 게시되고, 검토 전에는 게시되지 않는다")
    void dataPatternProposalPublishNeedsReviewOnly() {
        RuleProposal passed = proposalIn(ProposalStatus.REVIEW_PASSED, ProposalSource.DATA_PATTERN);
        passed.publish(1L);
        assertThat(passed.getStatus()).isEqualTo(ProposalStatus.PUBLISHED);

        for (ProposalStatus from : EnumSet.of(ProposalStatus.DRAFT, ProposalStatus.REVIEW_FAILED,
                ProposalStatus.HELD, ProposalStatus.PUBLISHED)) {
            RuleProposal proposal = proposalIn(from, ProposalSource.DATA_PATTERN);
            assertInvalidState(from, () -> proposal.publish(2L));
            assertThat(proposal.getStatus()).isEqualTo(from);
        }
    }

    // ================================================================ 3) 1:1 메시지

    @Test
    @DisplayName("팀원이 보낸 1:1 메시지는 PRIVATE이고 보낸 사람과 주인이 같다")
    void privateMessageFromMember() {
        Message message = Message.privateOf(1L, 1L, REPORTER_ID, SenderKind.MEMBER, MessageKind.CHAT,
                "확인 부탁해요", null, null, null);

        assertThat(message.getVisibility().name()).isEqualTo("PRIVATE");
        assertThat(message.getPrivateMemberId()).isEqualTo(REPORTER_ID);
        assertThat(message.getSenderMemberId()).isEqualTo(REPORTER_ID);
    }

    @Test
    @DisplayName("postPrivate는 넘긴 값을 저장하고 에이전트 발신이면 senderMemberId가 없다")
    void postPrivateStoresMessage() {
        long roomId = newRoom();
        long runId = insertRun(roomId, "PRIVATE", REPORTER_ID);
        long approvalId = insertApproval(insertProposal(roomId, null), 1);
        long originalId = insertPrivateMessage(roomId, REPORTER_ID);

        long id = messageService.postPrivate(new NewPrivateMessage(roomId, REPORTER_ID, SenderKind.AGENT,
                MessageKind.APPROVAL_CARD, "이렇게 올려도 될까요?", originalId, runId, approvalId)).getId();

        assertThat(row("messages", id))
                .containsEntry("room_id", roomId)
                .containsEntry("visibility", "PRIVATE")
                .containsEntry("private_member_id", REPORTER_ID)
                .containsEntry("sender_kind", "AGENT")
                .containsEntry("sender_member_id", null)
                .containsEntry("kind", "APPROVAL_CARD")
                .containsEntry("body", "이렇게 올려도 될까요?")
                .containsEntry("reply_to_id", originalId)
                .containsEntry("agent_run_id", runId)
                .containsEntry("approval_id", approvalId);
    }

    // 1:1 메시지가 팀 순번을 쓰면 팀 sequence에 빈 번호가 생겨 고충 접수 시각을 짐작할 수 있다(A070 노출 차단)
    @Test
    @DisplayName("팀 메시지 41 뒤에 1:1 접수·답장·승인 카드를 만들어도 다음 팀 메시지는 42다")
    void privateMessagesDoNotSkipTeamSequence() {
        long roomId = newRoom();
        insertMessage(roomId, 41, "TEAM", null);

        messageService.postPrivate(fromMember(roomId, REPORTER_ID, null));
        messageService.postPrivate(new NewPrivateMessage(roomId, REPORTER_ID, SenderKind.SYSTEM,
                MessageKind.PRIVATE_REPLY, "접수했어요", null, null, null));
        long approvalId = insertApproval(insertProposal(roomId, null), 1);
        messageService.postPrivate(new NewPrivateMessage(roomId, REPORTER_ID, SenderKind.AGENT,
                MessageKind.APPROVAL_CARD, "이렇게 올려도 될까요?", null, null, approvalId));
        Message next = messageService.postTeam(new com.teamplemate.conversation.service.NewTeamMessage(roomId,
                SenderKind.AGENT, null, MessageKind.CHAT, "팀 공지", null, null, null));

        assertThat(next.getSequence()).isEqualTo(42L);
    }

    @Test
    @DisplayName("1:1 메시지의 순번은 (방, 주인)마다 1부터 따로 센다")
    void privateSequenceIsPerOwner() {
        long roomId = newRoom();
        insertMessage(roomId, 5, "TEAM", null);

        Message a1 = messageService.postPrivate(fromMember(roomId, REPORTER_ID, null));
        Message b1 = messageService.postPrivate(fromMember(roomId, OTHER_MEMBER_ID, null));
        Message a2 = messageService.postPrivate(fromMember(roomId, REPORTER_ID, null));

        assertThat(a1.getSequence()).isEqualTo(1L);
        assertThat(b1.getSequence()).isEqualTo(1L);
        assertThat(a2.getSequence()).isEqualTo(2L);
    }

    @Test
    @DisplayName("에이전트·시스템이 보낸 1:1 메시지는 주인에게만 알리고 팀 알림은 없다")
    void privateNotificationGoesToOwnerOnly() {
        long roomId = newRoom();

        for (SenderKind sender : new SenderKind[] {SenderKind.AGENT, SenderKind.SYSTEM}) {
            messageService.postPrivate(new NewPrivateMessage(roomId, REPORTER_ID, sender,
                    MessageKind.PRIVATE_REPLY, "접수했어요.", null, null, null));
        }

        assertThat(push.memberCalls()).containsExactly(
                new FakePushPort.MemberCall(roomId, REPORTER_ID),
                new FakePushPort.MemberCall(roomId, REPORTER_ID));
        assertThat(push.teamCalls()).isEmpty();
    }

    @Test
    @DisplayName("팀원이 자기 1:1 대화에 쓴 메시지는 아무에게도 알리지 않는다")
    void memberPrivateMessageHasNoNotification() {
        messageService.postPrivate(fromMember(newRoom(), REPORTER_ID, null));

        assertThat(push.memberCalls()).isEmpty();
        assertThat(push.teamCalls()).isEmpty();
    }

    @Test
    @DisplayName("저장이 롤백된 1:1 메시지는 알리지 않는다")
    void rolledBackPrivateMessageIsNotNotified() {
        long roomId = newRoom();

        transaction.executeWithoutResult(status -> {
            messageService.postPrivate(new NewPrivateMessage(roomId, REPORTER_ID, SenderKind.AGENT,
                    MessageKind.PRIVATE_REPLY, "접수했어요.", null, null, null));
            status.setRollbackOnly();
        });

        assertThat(push.memberCalls()).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from messages where room_id = ?", Long.class, roomId))
                .isZero();
    }

    @Test
    @DisplayName("1:1 답장은 같은 방의 본인 1:1 메시지만 가리킨다: 타인·팀·다른 방 메시지는 404")
    void privateReplyTargetMustBeOwnPrivateMessage() {
        long roomId = newRoom();
        long othersMessage = insertPrivateMessage(roomId, OTHER_MEMBER_ID);
        long teamMessage = insertMessage(roomId, 100, "TEAM", null);
        long otherRoomMessage = insertPrivateMessage(newRoom(), REPORTER_ID);

        for (long target : new long[] {othersMessage, teamMessage, otherRoomMessage, MISSING_ID}) {
            assertThatThrownBy(() -> messageService.postPrivate(fromMember(roomId, REPORTER_ID, target)))
                    .isInstanceOfSatisfying(ApiException.class,
                            e -> assertThat(e.code()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));
        }
        // 거절된 답장은 저장되지 않는다(이 방에는 준비한 두 건만 있다)
        assertThat(jdbc.queryForObject("select count(*) from messages where room_id = ?", Long.class, roomId))
                .isEqualTo(2L);
    }

    // ================================================================ 3) 에이전트 실행

    @Test
    @DisplayName("startPrivate는 소유자가 있는 PRIVATE 실행을 QUEUED로 만들고 팀 실행과 thread를 나눈다")
    void startPrivateCreatesPrivateRun() {
        long roomId = newRoom();

        long runId = agentRuns.startPrivate(roomId, TriggerType.COMPLAINT_BATCH, "complaint-1", REPORTER_ID);
        long teamRunId = agentRuns.start(roomId, TriggerType.HOURLY, newKey());

        assertThat(row("agent_runs", runId))
                .containsEntry("room_id", roomId)
                .containsEntry("trigger_kind", "COMPLAINT_BATCH")
                .containsEntry("trigger_key", "complaint-1")
                .containsEntry("status", "QUEUED")
                .containsEntry("visibility", "PRIVATE")
                .containsEntry("private_member_id", REPORTER_ID);
        assertThat(row("agent_runs", runId).get("checkpoint_thread_id"))
                .isNotEqualTo(row("agent_runs", teamRunId).get("checkpoint_thread_id"));
    }

    // 두 번째 호출이 같은 ID를 돌려줄지 예외를 낼지는 Task 1에 정해진 것이 없어, 실행이 하나인지만 본다
    @Test
    @DisplayName("같은 사건으로 startPrivate를 두 번 불러도 실행은 하나다")
    void startPrivateDoesNotDuplicateRun() {
        long roomId = newRoom();
        agentRuns.startPrivate(roomId, TriggerType.COMPLAINT_BATCH, "complaint-1", REPORTER_ID);

        catchThrowable(() ->
                agentRuns.startPrivate(roomId, TriggerType.COMPLAINT_BATCH, "complaint-1", REPORTER_ID));

        assertThat(jdbc.queryForObject("select count(*) from agent_runs where room_id = ?", Long.class, roomId))
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("requireRun은 QUEUED·RUNNING 실행의 트리거, 공개 범위, 소유자, 트리거 키를 돌려준다")
    void requireRunReturnsContext() {
        long roomId = newRoom();
        long privateRun = agentRuns.startPrivate(roomId, TriggerType.COMPLAINT_BATCH, "complaint-1", REPORTER_ID);
        long teamRun = agentRuns.start(roomId, TriggerType.HOURLY, "hourly-1");

        var context = agentRuns.requireRun(roomId, privateRun);
        assertThat(context.trigger()).isEqualTo(TriggerType.COMPLAINT_BATCH);
        assertThat(context.visibility()).isEqualTo(RunVisibility.PRIVATE);
        assertThat(context.privateMemberId()).isEqualTo(REPORTER_ID);
        assertThat(context.triggerKey()).isEqualTo("complaint-1");

        update("agent_runs", "status", "RUNNING", teamRun);
        var teamContext = agentRuns.requireRun(roomId, teamRun);
        assertThat(teamContext.visibility()).isEqualTo(RunVisibility.TEAM);
        assertThat(teamContext.privateMemberId()).isNull();
    }

    @Test
    @DisplayName("requireRun은 다른 방의 실행과 없는 실행을 INVALID_RUN_CAPABILITY로 거절한다")
    void requireRunRejectsOtherRoomAndMissingRun() {
        long roomId = newRoom();
        long runId = agentRuns.startPrivate(roomId, TriggerType.COMPLAINT_BATCH, "complaint-1", REPORTER_ID);

        assertInvalidCapability(() -> agentRuns.requireRun(newRoom(), runId));
        assertInvalidCapability(() -> agentRuns.requireRun(roomId, MISSING_ID));
    }

    @Test
    @DisplayName("requireRun은 끝났거나 멈춘 실행을 INVALID_RUN_CAPABILITY로 거절한다")
    void requireRunRejectsInactiveRun() {
        long roomId = newRoom();
        long runId = agentRuns.startPrivate(roomId, TriggerType.COMPLAINT_BATCH, "complaint-1", REPORTER_ID);

        for (String status : new String[] {"INTERRUPTED", "SUCCEEDED", "FAILED", "LIMITED"}) {
            update("agent_runs", "status", status, runId);
            assertInvalidCapability(() -> agentRuns.requireRun(roomId, runId));
        }
    }

    @Test
    @DisplayName("interrupt는 QUEUED·RUNNING 실행을 INTERRUPTED로 바꾸고, 이후 그 실행은 쓸 수 없다")
    void interruptStopsRun() {
        long roomId = newRoom();
        long queued = agentRuns.startPrivate(roomId, TriggerType.COMPLAINT_BATCH, "complaint-1", REPORTER_ID);
        long running = agentRuns.startPrivate(roomId, TriggerType.COMPLAINT_BATCH, "complaint-2", REPORTER_ID);
        update("agent_runs", "status", "RUNNING", running);

        for (long runId : new long[] {queued, running}) {
            agentRuns.interrupt(runId);

            assertThat(row("agent_runs", runId)).containsEntry("status", "INTERRUPTED");
            assertInvalidCapability(() -> agentRuns.requireRun(roomId, runId));
        }
    }

    // ================================================================ 도우미

    /**
     * 모든 고충 상태에서 전이를 시도한다. allowed에서는 target이 되고, 나머지는 INVALID_STATE이며 상태가 그대로다.
     * undecided(문서가 갈리는 출발 상태)와 메서드로 만들 수 없는 VERIFIED는 검사하지 않는다.
     */
    private static void assertComplaintTransition(Consumer<Complaint> transition, ComplaintStatus target,
            Set<ComplaintStatus> allowed, Set<ComplaintStatus> undecided) {
        for (ComplaintStatus from : ComplaintStatus.values()) {
            if (from == ComplaintStatus.VERIFIED || undecided.contains(from)) {
                continue;
            }
            Complaint complaint = complaintIn(from);
            if (allowed.contains(from)) {
                assertThatCode(() -> transition.accept(complaint))
                        .as("%s에서 허용", from).doesNotThrowAnyException();
                assertThat(complaint.getStatus()).as("%s에서 전이한 결과", from).isEqualTo(target);
            } else {
                assertInvalidState(from, () -> transition.accept(complaint));
                assertThat(complaint.getStatus()).as("%s에서 거절", from).isEqualTo(from);
            }
        }
    }

    /** 고충에서 나온 제안의 모든 상태에서 전이를 시도한다. */
    private static void assertProposalTransition(Consumer<RuleProposal> transition, ProposalStatus target,
            Set<ProposalStatus> allowed) {
        for (ProposalStatus from : ProposalStatus.values()) {
            RuleProposal proposal = proposalIn(from, ProposalSource.COMPLAINT);
            if (allowed.contains(from)) {
                assertThatCode(() -> transition.accept(proposal))
                        .as("%s에서 허용", from).doesNotThrowAnyException();
                assertThat(proposal.getStatus()).as("%s에서 전이한 결과", from).isEqualTo(target);
            } else {
                assertInvalidState(from, () -> transition.accept(proposal));
                assertThat(proposal.getStatus()).as("%s에서 거절", from).isEqualTo(from);
            }
        }
    }

    /** 공개 메서드만 차례로 불러 원하는 상태의 고충을 만든다(저장하지 않는다). */
    private static Complaint complaintIn(ComplaintStatus status) {
        Complaint complaint = Complaint.receive(1L, REPORTER_ID, 1L);
        switch (status) {
            case RECEIVED -> { }
            case UNVERIFIED -> complaint.markUnverified(NOW);
            case RESOLVED -> complaint.resolve();
            case VERIFIED -> throw new IllegalArgumentException("VERIFIED를 만드는 메서드는 없다");
            default -> {
                complaint.startReview(1L, EVIDENCE);
                if (status == ComplaintStatus.REVIEWING) {
                    return complaint;
                }
                complaint.awaitApproval();
                if (status == ComplaintStatus.REJECTED) {
                    complaint.reject();
                } else if (status == ComplaintStatus.EXPIRED) {
                    complaint.expire();
                } else if (status == ComplaintStatus.APPROVED || status == ComplaintStatus.PUBLISHED) {
                    complaint.approve();
                    if (status == ComplaintStatus.PUBLISHED) {
                        complaint.publish();
                    }
                }
            }
        }
        return complaint;
    }

    /** 공개 메서드만 차례로 불러 원하는 상태의 제안을 만든다(저장하지 않는다). */
    private static RuleProposal proposalIn(ProposalStatus status, ProposalSource source) {
        RuleProposal proposal = draft(source, TEXT, OPTIONS, EVIDENCE);
        switch (status) {
            case DRAFT -> { }
            case REVIEW_FAILED -> proposal.markFailed(false);
            case HELD -> proposal.markFailed(true);
            default -> {
                proposal.markPassed(Instant.parse("2026-12-14T00:00:00Z"));
                if (status == ProposalStatus.REVIEW_PASSED) {
                    return proposal;
                }
                proposal.awaitApproval();
                if (status == ProposalStatus.REJECTED) {
                    proposal.reject();
                } else if (status == ProposalStatus.EXPIRED) {
                    proposal.expire();
                } else if (status == ProposalStatus.APPROVED || status == ProposalStatus.PUBLISHED) {
                    proposal.approve();
                    if (status == ProposalStatus.PUBLISHED) {
                        proposal.publish(1L);
                    }
                }
            }
        }
        return proposal;
    }

    private static RuleProposal draft(ProposalSource source, String text, List<String> options, String evidence) {
        Long complaintId = source == ProposalSource.COMPLAINT ? 1L : null;
        return RuleProposal.draft(1L, source, complaintId, 1L, text, options, evidence);
    }

    private static NewPrivateMessage fromMember(long roomId, long memberId, Long replyToId) {
        return new NewPrivateMessage(
                roomId, memberId, SenderKind.MEMBER, MessageKind.CHAT, "확인 부탁해요", replyToId, null, null);
    }

    private static void assertInvalidState(Object from, ThrowingCallable call) {
        assertThatThrownBy(call)
                .as("%s에서는 거절해야 한다", from)
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE));
    }

    private static void assertInvalidCapability(ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_RUN_CAPABILITY));
    }

    private static void assertCheckViolation(ThrowingCallable write) {
        assertThatThrownBy(write)
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("check constraint");
    }

    private static void assertForeignKeyViolation(ThrowingCallable write) {
        assertThatThrownBy(write)
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("foreign key constraint");
    }

    private static long newRoom() {
        return ROOM_IDS.incrementAndGet();
    }

    private static String newKey() {
        return UUID.randomUUID().toString();
    }

    /** 저장된 행을 컬럼 이름으로 읽는다. 테이블·컬럼 이름은 테스트 코드의 상수만 넘긴다. */
    private Map<String, Object> row(String table, long id) {
        return jdbc.queryForMap("select * from " + table + " where id = ?", id);
    }

    private void update(String table, String column, Object value, long id) {
        jdbc.update("update " + table + " set " + column + " = ? where id = ?", value, id);
    }

    // jsonb는 저장할 때 공백과 키 순서를 바꾸므로 문자열이 아니라 jsonb끼리 비교한다
    private boolean jsonEquals(String table, String column, String expected, long id) {
        return jdbc.queryForObject("select " + column + " = ?::jsonb from " + table + " where id = ?",
                Boolean.class, expected, id);
    }

    private void link(long complaintId, long proposalId) {
        update("complaints", "rule_proposal_id", proposalId, complaintId);
    }

    private void publishRow(long proposalId, long voteId) {
        update("rule_proposals", "published_vote_id", voteId, proposalId);
    }

    /** 방 안에서 다음 순번의 메시지를 넣는다. */
    private long insertPrivateMessage(long roomId, long memberId) {
        long next = jdbc.queryForObject(
                "select coalesce(max(sequence), 0) + 1 from messages where room_id = ?", Long.class, roomId);
        return insertMessage(roomId, next, "PRIVATE", memberId);
    }

    private long insertMessage(long roomId, long sequence, String visibility, Long privateMemberId) {
        return jdbc.queryForObject("""
                insert into messages (room_id, sequence, visibility, private_member_id, sender_kind, kind,
                                      body, created_at, updated_at)
                values (?, ?, ?, ?, 'AGENT', 'CHAT', '확인 부탁해요',
                        '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z')
                returning id
                """, Long.class, roomId, sequence, visibility, privateMemberId);
    }

    /** 분류 전(category NULL) 접수 상태의 고충과 그 원문 메시지를 넣는다. */
    private long insertComplaint(long roomId) {
        long messageId = insertPrivateMessage(roomId, REPORTER_ID);
        return jdbc.queryForObject("""
                insert into complaints (room_id, reporter_member_id, source_message_id, status,
                                        created_at, updated_at)
                values (?, ?, ?, 'RECEIVED', '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z')
                returning id
                """, Long.class, roomId, REPORTER_ID, messageId);
    }

    /** complaintId가 없으면 데이터 패턴 제안으로 넣는다. */
    private long insertProposal(long roomId, Long complaintId) {
        String source = complaintId == null ? "DATA_PATTERN" : "COMPLAINT";
        long runId = complaintId == null
                ? insertRun(roomId, "TEAM", null)
                : insertRun(roomId, "PRIVATE", REPORTER_ID);
        return jdbc.queryForObject("""
                insert into rule_proposals (room_id, source, complaint_id, agent_run_id, version, text, options,
                                            content_hash, status, evidence_snapshot, created_at, updated_at)
                values (?, ?, ?, ?, 1, '회의에 늦으면 시작 전에 알립니다.', '["찬성","반대"]'::jsonb,
                        repeat('a', 64), 'DRAFT', '{}'::jsonb,
                        '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z')
                returning id
                """, Long.class, roomId, source, complaintId, runId);
    }

    private void insertReview(long proposalId, int version, int attempt, String runKey) {
        jdbc.update("""
                insert into proposal_reviews (proposal_id, proposal_version, content_hash, attempt, passed,
                                              failure_reasons, review_run_key, created_at, updated_at)
                values (?, ?, repeat('a', 64), ?, false, '["TARGETING"]'::jsonb, ?,
                        '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z')
                """, proposalId, version, attempt, runKey);
    }

    private long insertApproval(long proposalId, int version) {
        return jdbc.queryForObject("""
                insert into proposal_approvals (proposal_id, proposal_version, content_hash, reporter_member_id,
                                                status, expires_at, created_at, updated_at)
                values (?, ?, repeat('a', 64), ?, 'PENDING', '2026-12-15T00:00:00Z',
                        '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z')
                returning id
                """, Long.class, proposalId, version, REPORTER_ID);
    }

    private long insertRun(long roomId, String visibility, Long privateMemberId) {
        return jdbc.queryForObject("""
                insert into agent_runs (room_id, trigger_kind, trigger_key, status, visibility, private_member_id,
                                        checkpoint_thread_id, created_at, updated_at)
                values (?, 'COMPLAINT_BATCH', ?, 'QUEUED', ?, ?, ?,
                        '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z')
                returning id
                """, Long.class, roomId, newKey(), visibility, privateMemberId, "room-" + roomId);
    }
}
