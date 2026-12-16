/*
 * vote의 VoteResultNoticePort를 conversation의 MessageService로 구현한다(이슈 #149).
 *
 * 메시지 종류는 기존 SUMMARY, 발신은 에이전트(SenderKind.AGENT)라 마이그레이션이 없다. 문장은 코드가 만든다(LLM 아님).
 * 알림은 postTeam(방 전체)을 쓴다. 재배분 결과는 팀 전체에 영향이 있는 일이라 특정 한 사람에게만 알리는
 * postTeamNotifying(팔로업·도움 요청처럼 대상이 한 명인 경우용)이 맞지 않는다.
 * postTeam은 부르는 쪽 트랜잭션에 합류한다.
 */
package com.teamplemate.conversation.port;

import com.teamplemate.conversation.entity.MessageKind;
import com.teamplemate.conversation.entity.SenderKind;
import com.teamplemate.conversation.service.MessageService;
import com.teamplemate.conversation.service.NewTeamMessage;
import com.teamplemate.vote.port.VoteResultNoticePort;
import org.springframework.stereotype.Component;

@Component
public class VoteResultNoticeAdapter implements VoteResultNoticePort {

    private final MessageService messages;

    public VoteResultNoticeAdapter(MessageService messages) {
        this.messages = messages;
    }

    @Override
    public void reassignApplied(long roomId, String label) {
        post(roomId, "재배분 투표 결과: '" + label + "'(으)로 정해서 적용했어요.");
    }

    @Override
    public void reassignCancelled(long roomId) {
        post(roomId, "재배분 투표 결과를 적용하지 못해 취소했어요. 투표 사이에 할 일이 바뀌었을 수 있어요.");
    }

    private void post(long roomId, String body) {
        messages.postTeam(new NewTeamMessage(roomId, SenderKind.AGENT, null, MessageKind.SUMMARY, body, null, null,
                null));
    }
}
