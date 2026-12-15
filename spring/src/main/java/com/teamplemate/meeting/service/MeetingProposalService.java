/*
 * 회의 제안 유스케이스(A103 propose_meeting). 확정이 아닌 "제안" 메시지를 팀 대화에 남긴다.
 *
 * 누가 부르나: ProposeMeetingToolController.
 * 무엇을 부르나: AgentRunService(비공개 실행 거절), MessageService(팀 메시지 저장).
 * 시간·장소는 정하지 않는다. 일정은 사람이 후보 조율·투표로 정한다. 메시지 종류는 messages.kind CHECK 때문에
 * SUMMARY를 쓴다(새 종류와 마이그레이션을 만들지 않는다).
 */
package com.teamplemate.meeting.service;

import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.conversation.dto.MessageResponse;
import com.teamplemate.conversation.entity.Message;
import com.teamplemate.conversation.entity.MessageKind;
import com.teamplemate.conversation.entity.SenderKind;
import com.teamplemate.conversation.service.MessageService;
import com.teamplemate.conversation.service.NewTeamMessage;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MeetingProposalService {

    private final AgentRunService runs;
    private final MessageService messages;

    public MeetingProposalService(AgentRunService runs, MessageService messages) {
        this.runs = runs;
        this.messages = messages;
    }

    /**
     * @param roomId      방 ID
     * @param runId       호출한 에이전트 실행 ID
     * @param reason      회의가 필요한 이유
     * @param agendaItems 제안 안건(빈 목록 가능)
     * @return 저장된 팀 메시지(Message 스키마)
     * @throws com.teamplemate.shared.error.ApiException 비공개(고충) 실행이면 INVALID_RUN_CAPABILITY.
     *         팀 대화에 메시지를 내면 제보 사실이 새기 때문이다
     */
    @Transactional
    public MessageResponse propose(long roomId, long runId, String reason, List<String> agendaItems) {
        runs.requireTeamRun(runId);
        Message sent = messages.postTeam(new NewTeamMessage(roomId, SenderKind.AGENT, null, MessageKind.SUMMARY,
                body(reason, agendaItems), null, runId, null));
        return MessageResponse.of(sent, runs.traceableRunIds(List.of(runId)).contains(runId));
    }

    /** 제안 문장 + 이유 + 안건 + "확정이 아닙니다" 안내. 정해진 일정처럼 읽히지 않게 마지막에 반드시 밝힌다. */
    private static String body(String reason, List<String> agendaItems) {
        StringBuilder text = new StringBuilder("회의를 제안합니다.\n이유: ").append(reason);
        if (!agendaItems.isEmpty()) {
            text.append("\n안건:");
            agendaItems.forEach(item -> text.append("\n- ").append(item));
        }
        return text.append("\n시간과 장소는 아직 정해지지 않았으며, 확정이 아닙니다.").toString();
    }
}
