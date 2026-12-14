/*
 * RunLaunch.toString이 context(답장 글 등 팀원이 쓴 본문)를 찍지 않는지 확인하는 단위 테스트(이슈 #34 최종 리뷰 수정).
 * 레코드의 기본 toString은 모든 필드를 찍어, 로그에 RunLaunch를 남기면 답장 글이 그대로 새기 때문이다.
 */
package com.teamplemate.agentrun;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.agentrun.entity.RunVisibility;
import com.teamplemate.agentrun.service.RunLaunch;
import com.teamplemate.agentrun.service.TriggerType;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RunLaunchTest {

    @Test
    @DisplayName("toString에는 runId, roomId, trigger, visibility만 있고 context 값은 없다")
    void toStringHidesContext() {
        RunLaunch launch = new RunLaunch(11L, 22L, TriggerType.REPLY, "reply-key", RunVisibility.TEAM, null,
                "room:22", Map.of("replyText", "비밀-답장-글", "nowAt", "2026-12-14T11:00:00Z"));

        String text = launch.toString();

        assertThat(text).contains("11", "22", "REPLY", "TEAM");
        assertThat(text).doesNotContain("비밀-답장-글").doesNotContain("replyText");
    }
}
