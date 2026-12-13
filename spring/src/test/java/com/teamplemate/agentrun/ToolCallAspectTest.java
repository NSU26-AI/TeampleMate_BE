/*
 * ToolCallAspect의 결과 기록(completeStep)이 실패하는 경우를 고정하는 단위 테스트.
 * 막으려는 문제: 기록 실패가 도구의 성공 결과나 원래 예외를 덮어써서, 이미 저장된 쓰기를 AI가 실패로 알고 다시 하는 것.
 */
package com.teamplemate.agentrun;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.shared.agent.AgentTool;
import com.teamplemate.shared.agent.ToolRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.beans.BeanUtils;

class ToolCallAspectTest {

    record Request(String runId, String roomId, String reasonSummary) implements ToolRequest {
    }

    static class Tool {

        @AgentTool(name = "probe", defaultReason = "확인했습니다.")
        public String run(Request request) {
            if (request.reasonSummary() != null) {
                throw new UnsupportedOperationException(request.reasonSummary());
            }
            return "결과";
        }
    }

    // Aspect 클래스는 패키지 밖에서 new 할 수 없어 리플렉션으로 만든다
    private static Tool proxy() throws Exception {
        AgentRunService runs = mock(AgentRunService.class);
        doThrow(new IllegalStateException("기록 실패")).when(runs).completeStep(anyLong(), anyInt(), any());
        var constructor = Class.forName("com.teamplemate.agentrun.service.ToolCallAspect")
                .getConstructor(AgentRunService.class);
        AspectJProxyFactory factory = new AspectJProxyFactory(new Tool());
        factory.addAspect(BeanUtils.instantiateClass(constructor, runs));
        return factory.getProxy();
    }

    @Test
    @DisplayName("결과 기록이 실패해도 도구의 결과가 그대로 나간다")
    void resultSurvivesRecordingFailure() throws Exception {
        assertThat(proxy().run(new Request("1", "1", null))).isEqualTo("결과");
    }

    @Test
    @DisplayName("결과 기록이 실패해도 도구의 원래 예외가 그대로 나간다")
    void originalExceptionSurvivesRecordingFailure() throws Exception {
        Tool tool = proxy();
        assertThatThrownBy(() -> tool.run(new Request("1", "1", "원래 실패")))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessage("원래 실패");
    }
}
