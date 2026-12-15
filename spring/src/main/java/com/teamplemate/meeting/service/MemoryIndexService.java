/*
 * 확정된 회의록의 기억 색인(RAG, A096의 데이터 쪽).
 *
 * 누가 부르나: 회의록 확정(MinutesConfirmedEvent, 커밋 뒤)과 재색인 호출자.
 * 무엇을 부르나: 결정·발언·회의록 저장소, EmbeddingClient(AI 서버), MemoryChunkRepository.
 *
 * 무엇을 색인하나: 확정된(confirmed)이고 결정됨(DECIDED)인 결정의 text를(미결 DEFERRED는 제외) DECISION 청크로, 그 결정의 근거 발언(source_utterance_ids)을
 * UTTERANCE 청크로 만든다. 한 발언이 여러 결정의 근거여도 청크는 한 번만 만든다. 청크의 version은 색인 시점의
 * 회의록 version이다. 문장은 외부 임베딩 서비스로 나가는데, 전사·추출 단계가 이미 같은 서비스로 원문을 보내므로
 * 같은 신뢰 경계다.
 *
 * 실패 처리: 확정 커밋 뒤(AFTER_COMMIT)에 실행하므로 임베딩 실패가 확정을 되돌리지 못한다. 이벤트 구독자는
 * 예외를 삼키고 로그에 예외 클래스 이름만 남긴다(회의 원문 로그 금지). 이때 청크는 만들지 않는다.
 * 재색인(reindexMeeting)은 임베딩을 먼저 끝낸 뒤에야 기존 청크를 지운다. 실패해도 이전 기억이 사라지지 않는다.
 */
package com.teamplemate.meeting.service;

import com.teamplemate.meeting.entity.Decision;
import com.teamplemate.meeting.entity.DecisionStatus;
import com.teamplemate.meeting.entity.MeetingMinutes;
import com.teamplemate.meeting.entity.MinutesState;
import com.teamplemate.meeting.entity.Utterance;
import com.teamplemate.meeting.port.EmbeddingClient;
import com.teamplemate.meeting.port.Embeddings;
import com.teamplemate.meeting.repository.DecisionRepository;
import com.teamplemate.meeting.repository.MeetingMinutesRepository;
import com.teamplemate.meeting.repository.MeetingRepository;
import com.teamplemate.meeting.repository.MemoryChunkRepository;
import com.teamplemate.meeting.repository.MemoryChunkRepository.NewChunk;
import com.teamplemate.meeting.repository.UtteranceRepository;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Service
public class MemoryIndexService {

    private static final Logger log = LoggerFactory.getLogger(MemoryIndexService.class);

    private final MeetingRepository meetings;
    private final MeetingMinutesRepository minutes;
    private final DecisionRepository decisions;
    private final UtteranceRepository utterances;
    private final EmbeddingClient embeddingClient;
    private final MemoryChunkRepository chunks;

    public MemoryIndexService(MeetingRepository meetings, MeetingMinutesRepository minutes,
            DecisionRepository decisions, UtteranceRepository utterances, EmbeddingClient embeddingClient,
            MemoryChunkRepository chunks) {
        this.meetings = meetings;
        this.minutes = minutes;
        this.decisions = decisions;
        this.utterances = utterances;
        this.embeddingClient = embeddingClient;
        this.chunks = chunks;
    }

    /**
     * 회의록 확정이 커밋된 뒤 색인한다. 확정 트랜잭션은 이미 끝났으므로 새 트랜잭션(REQUIRES_NEW)에서 읽고 쓴다.
     * 어떤 실패도 밖으로 던지지 않는다(확정은 이미 성공했다). 색인이 빠진 회의는 reindexMeeting으로 다시 만들 수 있다.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onMinutesConfirmed(MinutesConfirmedEvent event) {
        try {
            reindexMeeting(event.meetingId());
        } catch (RuntimeException e) {
            // 메시지에 회의 원문이 있을 수 있어 예외 클래스만 남긴다
            log.warn("회의 기억 색인 실패 meetingId={} reason={}", event.meetingId(), e.getClass().getSimpleName());
        }
    }

    /**
     * 한 회의의 청크를 지우고 현재 확정된 결정으로 다시 만든다. 확정된 회의록이 아니거나 회의가 없으면 아무것도 하지 않는다.
     * 임베딩이 실패하면 예외를 던지고 기존 청크는 그대로 둔다.
     */
    @Transactional
    public void reindexMeeting(long meetingId) {
        var meeting = meetings.findById(meetingId).orElse(null);
        MeetingMinutes confirmed = minutes.findByMeetingId(meetingId).orElse(null);
        if (meeting == null || confirmed == null || confirmed.getState() != MinutesState.CONFIRMED) {
            return;
        }
        List<Decision> confirmedDecisions = decisions.findByMeetingIdOrderById(meetingId).stream()
                .filter(Decision::isConfirmed)
                // 미결(DEFERRED)은 아직 정해지지 않은 일이라 "회의에서 결정한 것"으로 기억하면 틀린 답이 나온다.
                // 근거 발언도 이 목록의 결정에서만 모으므로 함께 빠진다
                .filter(decision -> decision.getStatus() == DecisionStatus.DECIDED).toList();

        // 청크가 될 문장을 (종류, ID) 순서대로 모은다. 발언은 이 회의 것만, 중복 없이 모은다
        Map<Long, String> utteranceTexts = utteranceTexts(meetingId, confirmedDecisions);
        List<NewChunk> pending = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        for (Decision decision : confirmedDecisions) {
            texts.add(decision.getText());
            pending.add(new NewChunk("DECISION", decision.getId(), decision.getText(), null));
        }
        for (Map.Entry<Long, String> entry : utteranceTexts.entrySet()) {
            texts.add(entry.getValue());
            pending.add(new NewChunk("UTTERANCE", entry.getKey(), entry.getValue(), null));
        }

        // 임베딩을 먼저 끝낸다. 여기서 실패하면 아래 삭제까지 가지 않아 이전 청크가 남는다
        Embeddings embedded = texts.isEmpty() ? new Embeddings(null, List.of()) : embeddingClient.embed(texts);
        if (embedded.vectors().size() != texts.size()) {
            throw new IllegalStateException("임베딩 개수가 문장 수와 다릅니다.");
        }

        chunks.deleteByMeetingId(meetingId);
        for (int i = 0; i < pending.size(); i++) {
            NewChunk chunk = pending.get(i);
            chunks.insert(meeting.getRoomId(), meetingId, confirmed.getVersion(), embedded.model(),
                    new NewChunk(chunk.sourceType(), chunk.sourceId(), chunk.text(), embedded.vectors().get(i)));
        }
    }

    // 확정된 결정들의 근거 발언 ID를 중복 없이 모아, 이 회의에 속한 발언의 원문만 ID 순서대로 돌려준다
    private Map<Long, String> utteranceTexts(long meetingId, List<Decision> confirmedDecisions) {
        Set<Long> ids = new LinkedHashSet<>();
        for (Decision decision : confirmedDecisions) {
            if (decision.getSourceUtteranceIds() != null) {
                ids.addAll(decision.getSourceUtteranceIds());
            }
        }
        Map<Long, String> byId = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return byId;
        }
        // 다른 회의의 발언 ID가 섞여 있어도 이 회의 것만 색인한다
        utterances.findAllById(ids).stream().filter(u -> u.getMeetingId() == meetingId)
                .sorted(java.util.Comparator.comparing(Utterance::getId))
                .forEach(u -> byId.put(u.getId(), u.getText()));
        return byId;
    }
}
