/*
 * 팀 대화 조회(A070), 내 1:1 대화 조회(A072), 메시지 판단 기록 조회(A078).
 * A070은 TEAM 메시지만 읽는다. 1:1(PRIVATE) 메시지는 본인 것이어도 목록에 나가지 않는다.
 * A078은 원본 메시지의 접근 권한을 그대로 따른다(본인의 1:1 메시지는 본인이 볼 수 있다).
 *
 * 누가 부르나: MessageController, complaint의 PrivateMessageController(A072). 방 구성원 확인은 호출자가 먼저 한다.
 * 무엇을 부르나: MessageRepository, agentrun의 AgentRunService(판단 기록 공개 여부),
 *               TraceQueryService(판단 기록 내용).
 */
package com.teamplemate.conversation.service;

import com.teamplemate.agentrun.dto.TraceResponse;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.TraceQueryService;
import com.teamplemate.conversation.dto.MessagePage;
import com.teamplemate.conversation.dto.MessageResponse;
import com.teamplemate.conversation.entity.Message;
import com.teamplemate.conversation.entity.Visibility;
import com.teamplemate.conversation.repository.MessageRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MessageQueryService {

    // openapi limit: 기본 20, 1~100(할 일 목록과 같다)
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;

    private final MessageRepository messages;
    private final AgentRunService runs;

    private final TraceQueryService traces;

    public MessageQueryService(MessageRepository messages, AgentRunService runs, TraceQueryService traces) {
        this.messages = messages;
        this.runs = runs;
        this.traces = traces;
    }

    /**
     * 최신순 한 페이지.
     *
     * @param cursor 이전 응답의 nextCursor(마지막으로 보낸 메시지의 순번). 처음이면 null
     * @param limit  null이면 20
     * @throws ApiException cursor나 limit이 잘못되면 VALIDATION_ERROR
     */
    @Transactional(readOnly = true)
    public MessagePage page(long roomId, String cursor, Integer limit) {
        int size = size(limit);
        // 다음 페이지가 있는지 알려고 1건을 더 읽는다
        return toPage(messages.findByRoomIdAndVisibilityAndSequenceLessThanOrderBySequenceDesc(roomId,
                Visibility.TEAM, before(cursor), Limit.of(size + 1)), size, runs::traceableRunIds);
    }

    /**
     * 한 팀원의 1:1 대화를 최신순 한 페이지(A072). cursor, limit, 예외는 page와 같다.
     *
     * 본인의 비공개 실행이 만든 메시지는 traceAvailable이 true다(본인에게만 보이는 목록이다).
     *
     * @param memberId 대화의 주인. 반드시 인증에서 얻은 본인 ID를 넘긴다(요청 값으로 받지 않는다)
     */
    @Transactional(readOnly = true)
    public MessagePage privatePage(long roomId, long memberId, String cursor, Integer limit) {
        int size = size(limit);
        return toPage(messages.findByRoomIdAndVisibilityAndPrivateMemberIdAndSequenceLessThanOrderBySequenceDesc(
                roomId, Visibility.PRIVATE, memberId, before(cursor), Limit.of(size + 1)), size,
                ids -> runs.traceableRunIdsForOwner(ids, memberId));
    }

    // size+1건까지 읽은 결과를 응답 한 페이지로 바꾼다.
    // traceable은 실행 ID들 중 판단 기록을 열 수 있는 것을 고른다(팀 목록과 본인 1:1 목록의 규칙이 다르다)
    private MessagePage toPage(List<Message> found, int size, Function<List<Long>, Set<Long>> traceable) {
        List<Message> page = found.subList(0, Math.min(size, found.size()));
        String nextCursor = found.size() > size ? String.valueOf(page.get(size - 1).getSequence()) : null;

        Set<Long> traceableIds = traceable.apply(
                page.stream().map(Message::getAgentRunId).filter(Objects::nonNull).distinct().toList());
        List<MessageResponse> items = page.stream()
                .map(message -> MessageResponse.of(message,
                        message.getAgentRunId() != null && traceableIds.contains(message.getAgentRunId())))
                .toList();
        return new MessagePage(items, nextCursor);
    }

    /**
     * 메시지를 만든 실행의 판단 기록(A078).
     *
     * @param requesterMemberId 조회하는 팀원
     * @throws ApiException 이 방에 없는 메시지, 타인의 1:1 메시지, 실행이 없는 메시지, 볼 수 없는 실행이면
     *                      모두 RESOURCE_NOT_FOUND(존재 여부를 숨긴다)
     */
    @Transactional(readOnly = true)
    public TraceResponse trace(long roomId, long messageId, long requesterMemberId) {
        Message message = messages.findById(messageId)
                .filter(found -> found.getRoomId() == roomId)
                .filter(found -> found.getVisibility() == Visibility.TEAM
                        || Objects.equals(found.getPrivateMemberId(), requesterMemberId))
                .filter(found -> found.getAgentRunId() != null)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        long runId = message.getAgentRunId();
        // 팀 메시지에서 고충 처리 실행이 열리면 고충 접수 사실이 드러난다
        if (message.getVisibility() == Visibility.TEAM && runs.isComplaintBatch(runId)) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        return traces.trace(roomId, runId, requesterMemberId);
    }

    private static int size(Integer limit) {
        int size = limit == null ? DEFAULT_LIMIT : limit;
        if (size < 1 || size > MAX_LIMIT) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "limit은 1~100이어야 합니다.");
        }
        return size;
    }

    private static long before(String cursor) {
        if (cursor == null) {
            return Long.MAX_VALUE;
        }
        try {
            return Long.parseLong(cursor);
        } catch (NumberFormatException e) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "cursor가 올바르지 않습니다.");
        }
    }
}
