/*
 * 컨트롤러 메서드가 에이전트 도구임을 표시한다. 이 표시가 붙은 호출은 agentrun의 ToolCallAspect가 감싸
 * 실행 권한 확인, 호출 한도(도구 8회·쓰기 3회) 차감, agent_steps 기록을 한다.
 *
 * 붙이는 법: 인자 중 하나가 ToolRequest를 구현한 @Valid 본문이어야 한다.
 * 상태를 바꾸는 도구는 반드시 write = true로 한다(빠뜨리면 쓰기 3회 한도가 적용되지 않는다).
 */
package com.teamplemate.shared.agent;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

// @Retention(RUNTIME): 실행 중에 Aspect가 읽을 수 있게 남긴다
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface AgentTool {

    /** 도구 이름. agent_steps.tool_name에 저장한다. */
    String name();

    /** 상태를 바꾸는 쓰기 도구인지. */
    boolean write() default false;

    /**
     * AI가 보낸 판단 이유를 저장할지. 고충을 다루는 도구는 false로 한다. 그러면 어떤 실행에서 불러도
     * defaultReason만 저장한다(AI 문장에 고충 원문이 섞일 수 있다, CLAUDE.md 7절).
     */
    boolean keepsAiReason() default true;

    /** AI가 이유를 보내지 않았거나 쓸 수 없을 때 저장하는 고정 문장(500자 이내). */
    String defaultReason();
}
