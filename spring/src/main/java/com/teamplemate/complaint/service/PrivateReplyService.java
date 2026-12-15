/*
 * 1:1 답장 보내기(A105 send_private_message). 수신자는 요청이 아니라 실행의 주인으로 서버가 정한다.
 * 다른 팀원에게 고충 이야기가 가는 길을 만들지 않기 위해서다(openapi PrivateReplyInput).
 *
 * 누가 부르나: RuleProposalController. 도구 한도와 호출 기록은 그 앞의 ToolCallAspect가 처리한다.
 * 무엇을 부르나: agentrun의 AgentRunService, conversation의 MessageService, ComplaintRepository, NextCheckScheduler.
 */
package com.teamplemate.complaint.service;

import com.teamplemate.agentrun.entity.RunVisibility;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.RunContext;
import com.teamplemate.complaint.entity.ComplaintStatus;
import com.teamplemate.complaint.repository.ComplaintRepository;
import com.teamplemate.conversation.dto.MessageResponse;
import com.teamplemate.conversation.entity.MessageKind;
import com.teamplemate.conversation.entity.SenderKind;
import com.teamplemate.conversation.service.MessageService;
import com.teamplemate.conversation.service.NewPrivateMessage;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PrivateReplyService {

    // 고충 처리 실행의 트리거 키. 이 형식으로 실행을 만든다(startPrivate).
    // 검토에 실패해 다시 만든 실행은 -retry-{처리 시각}이 붙는다(이슈 #73)
    private static final Pattern COMPLAINT_KEY =
            Pattern.compile("complaint-([1-9][0-9]{0,17})(?:-retry-[0-9]{1,18})?");

    private final AgentRunService runs;
    private final MessageService messages;
    private final ComplaintRepository complaints;
    private final NextCheckScheduler schedule;

    public PrivateReplyService(AgentRunService runs, MessageService messages, ComplaintRepository complaints,
            NextCheckScheduler schedule) {
        this.runs = runs;
        this.messages = messages;
        this.complaints = complaints;
        this.schedule = schedule;
    }

    /**
     * 실행의 주인에게 1:1 답장을 보낸다. 그 실행이 다루는 고충이 분류를 마친 RECEIVED면(초안 없이 답하는 경우)
     * UNVERIFIED로 바꾸고 다음 배치에서 다시 본다.
     *
     * @throws ApiException 그 방의 살아 있는 실행이 아니면 INVALID_RUN_CAPABILITY, PRIVATE 실행이 아니면 FORBIDDEN
     */
    @Transactional
    public MessageResponse reply(long roomId, long runId, String text) {
        RunContext run = runs.requireRun(roomId, runId);
        if (run.visibility() != RunVisibility.PRIVATE) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        // 고충 행을 메시지(방 잠금)보다 먼저 잠근다. 분류 저장(ComplaintClassificationWriter)과 순서가 같아야
        // 서로의 잠금을 기다리며 멈추지 않는다
        markUnverified(roomId, run);
        return MessageResponse.of(messages.postPrivate(new NewPrivateMessage(roomId, run.privateMemberId(),
                SenderKind.AGENT, MessageKind.PRIVATE_REPLY, text, null, runId, null)), false);
    }

    private void markUnverified(long roomId, RunContext run) {
        Matcher key = COMPLAINT_KEY.matcher(run.triggerKey());
        if (!key.matches()) {
            return;
        }
        complaints.findByIdForUpdate(Long.parseLong(key.group(1)))
                .filter(complaint -> complaint.getRoomId() == roomId
                        && complaint.getReporterMemberId() == run.privateMemberId()
                        && complaint.getStatus() == ComplaintStatus.RECEIVED
                        // 분류 전에 UNVERIFIED가 되면 분류 배치(RECEIVED만 읽는다)에서 빠진다
                        && complaint.getCategory() != null)
                .ifPresent(complaint -> complaint.markUnverified(schedule.nextCheckAt(roomId)));
    }
}
