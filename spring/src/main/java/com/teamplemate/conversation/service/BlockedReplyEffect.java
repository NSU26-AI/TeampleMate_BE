/*
 * "막혔어요" 답장: 도와줄 팀원이 정해졌으면 팀 대화에 도움 요청을 남기고 그 사람에게만 알린다(F-11).
 * 연결 대상이 없거나 답장한 본인이면 분류만 저장한다.
 */
package com.teamplemate.conversation.service;

import com.teamplemate.conversation.entity.MessageKind;
import com.teamplemate.conversation.entity.ReplyClass;
import com.teamplemate.conversation.entity.SenderKind;
import com.teamplemate.conversation.port.MemberDisplayNamePort;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.task.service.TaskAssignmentService;
import com.teamplemate.task.service.TaskQueryService;
import org.springframework.stereotype.Component;

@Component
class BlockedReplyEffect implements ReplyClassEffect {

    private final TaskAssignmentService assignments;
    private final TaskQueryService tasks;
    private final MemberDisplayNamePort names;
    private final MessageService messages;

    BlockedReplyEffect(TaskAssignmentService assignments, TaskQueryService tasks, MemberDisplayNamePort names,
            MessageService messages) {
        this.assignments = assignments;
        this.tasks = tasks;
        this.names = names;
        this.messages = messages;
    }

    @Override
    public ReplyClass handles() {
        return ReplyClass.BLOCKED;
    }

    /** @throws ApiException 연결 대상이 이 방의 활성 멤버가 아니면 INVALID_STATE */
    @Override
    public void apply(Context context) {
        Long helper = context.connectedMemberId();
        // 연결 대상은 LLM이 고르므로 막혔다고 답한 본인이 올 수 있다. 본인에게 도움을 요청하지 않는다
        if (helper == null || helper == context.memberId()) {
            return;
        }
        if (!assignments.isActiveMember(context.roomId(), context.taskId(), helper)) {
            throw new ApiException(ErrorCode.INVALID_STATE, "이 방의 활성 팀원에게만 도움을 요청할 수 있습니다.");
        }
        // 문장은 코드가 만든다. 이름은 도움을 요청받는 사람의 것이고, 모르면 붙이지 않는다
        String title = tasks.get(context.roomId(), context.taskId()).title();
        String body = names.find(context.roomId(), helper).map(name -> name + "님, ").orElse("")
                + "‘" + title + "’에 도움이 필요해요";
        messages.postTeamNotifying(new NewTeamMessage(context.roomId(), SenderKind.AGENT, null, MessageKind.CHAT,
                body, null, context.runId(), null), helper);
    }
}
