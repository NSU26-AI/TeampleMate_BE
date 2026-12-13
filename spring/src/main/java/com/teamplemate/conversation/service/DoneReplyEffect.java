/* "다 했어요" 답장: 할 일의 남은 단계를 모두 완료한다(F-11, API 명세 A071·A100). task 서비스를 부른다. */
package com.teamplemate.conversation.service;

import com.teamplemate.conversation.entity.ReplyClass;
import com.teamplemate.task.service.TaskChecklistService;
import org.springframework.stereotype.Component;

@Component
class DoneReplyEffect implements ReplyClassEffect {

    private final TaskChecklistService checklists;

    DoneReplyEffect(TaskChecklistService checklists) {
        this.checklists = checklists;
    }

    @Override
    public ReplyClass handles() {
        return ReplyClass.DONE;
    }

    @Override
    public void apply(Context context) {
        checklists.completeAll(context.roomId(), context.taskId(), context.memberId());
    }
}
