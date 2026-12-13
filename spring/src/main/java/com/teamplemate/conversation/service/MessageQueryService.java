/*
 * 팀 대화 조회(A070). TEAM 메시지만 읽는다. 1:1(PRIVATE) 메시지는 본인 것이어도 여기서 나가지 않는다.
 *
 * 누가 부르나: MessageController. 방 구성원 확인은 호출자가 먼저 한다.
 * 무엇을 부르나: MessageRepository, agentrun의 AgentRunService(판단 기록 공개 여부).
 */
package com.teamplemate.conversation.service;

import com.teamplemate.agentrun.service.AgentRunService;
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

    public MessageQueryService(MessageRepository messages, AgentRunService runs) {
        this.messages = messages;
        this.runs = runs;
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
        int size = limit == null ? DEFAULT_LIMIT : limit;
        if (size < 1 || size > MAX_LIMIT) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "limit은 1~100이어야 합니다.");
        }
        // 다음 페이지가 있는지 알려고 1건을 더 읽는다
        List<Message> found = messages.findByRoomIdAndVisibilityAndSequenceLessThanOrderBySequenceDesc(roomId,
                Visibility.TEAM, before(cursor), Limit.of(size + 1));
        List<Message> page = found.subList(0, Math.min(size, found.size()));
        String nextCursor = found.size() > size ? String.valueOf(page.get(size - 1).getSequence()) : null;

        Set<Long> teamRuns = runs.teamRunIds(
                page.stream().map(Message::getAgentRunId).filter(Objects::nonNull).distinct().toList());
        List<MessageResponse> items = page.stream()
                .map(message -> MessageResponse.of(message,
                        message.getAgentRunId() != null && teamRuns.contains(message.getAgentRunId())))
                .toList();
        return new MessagePage(items, nextCursor);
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
