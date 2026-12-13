/*
 * task의 ReassignVoteAnnouncementPort를 conversation의 MessageService로 구현한다.
 * postTeam은 부르는 쪽 트랜잭션에 합류하므로, 투표 생성이 롤백되면 메시지도 남지 않는다.
 */
package com.teamplemate.conversation.port;

import com.teamplemate.conversation.entity.MessageKind;
import com.teamplemate.conversation.entity.SenderKind;
import com.teamplemate.conversation.service.MessageService;
import com.teamplemate.conversation.service.NewTeamMessage;
import com.teamplemate.task.port.ReassignVoteAnnouncementPort;
import org.springframework.stereotype.Component;

@Component
public class ReassignVoteAnnouncementAdapter implements ReassignVoteAnnouncementPort {

    private final MessageService messages;

    public ReassignVoteAnnouncementAdapter(MessageService messages) {
        this.messages = messages;
    }

    @Override
    public void announce(long roomId, long runId, long voteId, String body) {
        messages.postTeam(new NewTeamMessage(roomId, SenderKind.AGENT, null, MessageKind.VOTE, body, null, runId,
                voteId));
    }
}
