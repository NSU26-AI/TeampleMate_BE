/*
 * 답장 분류 저장(A100 save_reply_class). 분류는 AI가 고르고, 그 효과는 코드가 적용한다(API 명세 ReplyClassInput).
 * 분류 저장과 효과는 한 트랜잭션이다. 효과가 거절되면 분류도 남지 않는다.
 *
 * 누가 부르나: MessageToolController.
 * 무엇을 부르나: FollowupRepository, MessageRepository, 분류별 ReplyClassEffect, task의 TaskQueryService(응답).
 */
package com.teamplemate.conversation.service;

import com.teamplemate.conversation.entity.Followup;
import com.teamplemate.conversation.entity.Message;
import com.teamplemate.conversation.entity.ReplyClass;
import com.teamplemate.conversation.repository.FollowupRepository;
import com.teamplemate.conversation.repository.MessageRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.task.dto.TaskResponse;
import com.teamplemate.task.service.TaskQueryService;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReplyClassService {

    private final FollowupRepository followups;
    private final MessageRepository messages;
    private final TaskQueryService tasks;
    private final Map<ReplyClass, ReplyClassEffect> effects;

    // Spring은 List<인터페이스> 인자에 그 인터페이스를 구현한 빈을 모두 넣어 준다
    ReplyClassService(FollowupRepository followups, MessageRepository messages, TaskQueryService tasks,
            List<ReplyClassEffect> effects) {
        this.followups = followups;
        this.messages = messages;
        this.tasks = tasks;
        this.effects = effects.stream()
                .collect(Collectors.toMap(ReplyClassEffect::handles, Function.identity()));
    }

    /**
     * 팔로업 답장의 분류를 저장하고 효과를 적용한다. 같은 분류를 다시 보내면 아무것도 바꾸지 않는다.
     *
     * @param connectedMemberId BLOCKED에서 도움을 요청할 팀원. 없으면 null
     * @return 질문이 물었던 할 일
     * @throws ApiException 이 방의 팔로업 답장이 아니면 RESOURCE_NOT_FOUND, 보낸 사람이 질문 대상이 아니거나
     *                      이미 다른 분류가 있거나 효과를 적용할 수 없으면 INVALID_STATE
     */
    @Transactional
    public TaskResponse classify(long roomId, long runId, long replyMessageId, ReplyClass classification,
            Long connectedMemberId) {
        // 행을 잠가, 동시에 온 분류 요청이 효과를 두 번 적용하지 않게 한다
        Followup followup = followups.findForUpdateByRoomIdAndReplyMessageId(roomId, replyMessageId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        // 답장 소유자와 질문 대상이 같은 사람이어야 한다(API 명세 A100)
        Long sender = messages.findById(replyMessageId).map(Message::getSenderMemberId).orElse(null);
        if (!Objects.equals(sender, followup.getMemberId())) {
            throw new ApiException(ErrorCode.INVALID_STATE, "질문 대상이 보낸 답장이 아닙니다.");
        }

        if (followup.getReplyClass() == null) {
            followup.classify(classification);
            ReplyClassEffect effect = effects.get(classification);
            if (effect != null) {
                effect.apply(new ReplyClassEffect.Context(roomId, followup.getTaskId(), followup.getMemberId(),
                        connectedMemberId, runId));
            }
        } else if (followup.getReplyClass() != classification) {
            throw new ApiException(ErrorCode.INVALID_STATE, "이미 다른 분류로 저장한 답장입니다.");
        }
        return tasks.get(roomId, followup.getTaskId());
    }
}
