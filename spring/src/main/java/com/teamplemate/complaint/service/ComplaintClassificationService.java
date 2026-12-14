/*
 * 접수한(RECEIVED) 고충 중 아직 분류하지 않은 것을 AI로 분류한다.
 *
 * 누가 부르나: ComplaintBatchService(고충 처리 시각의 배치).
 * 무엇을 부르나: 원문은 conversation의 MessageService, 분류는 ComplaintClassifierPort,
 *               팀원 이름은 MemberNamePort, 저장은 ComplaintClassificationWriter.
 *
 * 이 클래스에는 @Transactional을 두지 않는다. AI 호출이 최대 90초라 그동안 DB 연결을 붙잡지 않기 위해서다.
 * 로그에는 고충 ID와 예외 종류만 남긴다. 예외 메시지와 스택에는 원문이 섞일 수 있다(CLAUDE.md 7절).
 */
package com.teamplemate.complaint.service;

import com.teamplemate.complaint.entity.Complaint;
import com.teamplemate.complaint.entity.ComplaintStatus;
import com.teamplemate.complaint.port.ComplaintClassifierPort;
import com.teamplemate.complaint.port.ComplaintClassifierPort.Classification;
import com.teamplemate.complaint.port.MemberNamePort;
import com.teamplemate.complaint.repository.ComplaintRepository;
import com.teamplemate.conversation.service.MessageService;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class ComplaintClassificationService {

    private static final Logger log = LoggerFactory.getLogger(ComplaintClassificationService.class);

    private final ComplaintRepository complaints;
    private final MessageService messages;
    private final ComplaintClassifierPort classifier;
    private final MemberNamePort memberNames;
    private final ComplaintSummaryPolicy summaries;
    private final ComplaintClassificationWriter writer;

    public ComplaintClassificationService(ComplaintRepository complaints, MessageService messages,
            ComplaintClassifierPort classifier, MemberNamePort memberNames, ComplaintSummaryPolicy summaries,
            ComplaintClassificationWriter writer) {
        this.complaints = complaints;
        this.messages = messages;
        this.classifier = classifier;
        this.memberNames = memberNames;
        this.summaries = summaries;
        this.writer = writer;
    }

    /**
     * 이 방의 분류 전 고충을 접수 순서대로 하나씩 분류한다. 실패한 건은 RECEIVED로 남기고 다음 건을
     * 계속한다. 재시도는 ComplaintBatchService가 처리 시각 직후 10분 창 안에서만 이 메서드를 부르는 동안에만
     * 일어난다. 창이 지나면 다음 처리 시각의 창까지 분류하지 않는다(원문이 매분 외부로 나가는 것을 막기 위해서다).
     *
     * @param cutoff 이 시각까지(같은 시각 포함) 접수한 고충만 분류한다. 접수 즉시 처리하지 않기 위한 기준이다(PRD F-13)
     * @return 분류를 저장한 건수
     */
    public int classifyDue(long roomId, Instant cutoff) {
        int classified = 0;
        for (Complaint complaint : complaints.findByRoomIdAndStatusAndCategoryIsNullAndCreatedAtLessThanEqualOrderById(
                roomId, ComplaintStatus.RECEIVED, cutoff)) {
            try {
                if (classify(complaint)) {
                    classified++;
                }
            } catch (RuntimeException e) {
                log.warn("고충 분류 실패 complaintId={} error={}", complaint.getId(), e.getClass().getSimpleName());
            }
        }
        return classified;
    }

    private boolean classify(Complaint complaint) {
        long roomId = complaint.getRoomId();
        String text = messages.privateBody(roomId, complaint.getReporterMemberId(), complaint.getSourceMessageId());
        Classification result = classifier.classify(roomId, complaint.getId(), text);
        // 심각한 고충은 AI 요약을 쓰지 않고 기본 문장을 저장한다. 그래서 이름 검사가 필요 없고,
        // 이름 목록(A 연동)을 못 읽어도 상담 안내가 막히지 않는다.
        // 그 밖에는 이름 목록을 못 읽으면 여기서 예외가 나 아무것도 저장하지 않는다
        String summary = result.serious()
                ? summaries.defaultSentence(result.category())
                : summaries.safeSummary(result.category(), result.summary(), text,
                        memberNames.findAllNames(roomId));
        return writer.apply(complaint.getId(), result.category(), summary, result.serious());
    }
}
