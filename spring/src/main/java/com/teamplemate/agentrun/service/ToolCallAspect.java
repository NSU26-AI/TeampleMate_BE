/*
 * @AgentTool이 붙은 컨트롤러 메서드를 감싸는 Aspect.
 * 흐름: 판단 이유 고르기 → 호출 자리 예약(권한·한도 확인) → 도구 실행 → 결과 코드 기록.
 *
 * 누가 부르나: Spring AOP 프록시. 요청 검증(@Valid)을 통과한 호출만 여기에 온다(400은 한도를 쓰지 않는다).
 * 무엇을 부르나: AgentRunService. 컨트롤러와 도구 서비스에는 한도·기록 코드가 섞이지 않는다.
 */
package com.teamplemate.agentrun.service;

import com.teamplemate.shared.agent.AgentTool;
import com.teamplemate.shared.agent.ToolRequest;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.Arrays;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Aspect
@Component
public class ToolCallAspect {

    // agent_steps.reason_summary의 길이
    private static final int MAX_REASON_LENGTH = 500;

    private static final Logger log = LoggerFactory.getLogger(ToolCallAspect.class);

    private final AgentRunService runs;

    public ToolCallAspect(AgentRunService runs) {
        this.runs = runs;
    }

    // @Around: 대상 메서드의 앞뒤를 감싼다. proceed()를 불러야 도구가 실행된다.
    // "@annotation(tool)"은 @AgentTool이 붙은 메서드를 고르고 그 애노테이션을 tool 인자로 넘겨준다
    @Around("@annotation(tool)")
    Object record(ProceedingJoinPoint call, AgentTool tool) throws Throwable {
        ToolRequest request = Arrays.stream(call.getArgs())
                .filter(ToolRequest.class::isInstance)
                .map(ToolRequest.class::cast)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("@AgentTool 메서드에 ToolRequest 인자가 없습니다."));
        long runId = Long.parseLong(request.runId());

        // 여기서 예외가 나면(403, 429) 도구는 실행되지 않는다
        int sequence = runs.reserveStep(Long.parseLong(request.roomId()), runId, tool.name(),
                reason(runId, request, tool), tool.write());

        Object result;
        try {
            result = call.proceed();
        } catch (ApiException e) {
            complete(runId, sequence, e.code().name());
            throw e;
        } catch (Throwable e) {
            complete(runId, sequence, ErrorCode.INTERNAL_ERROR.name());
            throw e;
        }
        complete(runId, sequence, "OK");
        return result;
    }

    // 결과 코드 기록은 부가 작업이다. 여기서 실패해도 도구의 결과나 원래 예외를 바꾸지 않는다.
    // (이미 커밋된 쓰기를 실패로 알리면 AI가 같은 일을 다시 한다. 기록은 IN_PROGRESS로 남는다.)
    // 예외 메시지에는 민감한 글이 섞일 수 있어 타입만 남긴다(CLAUDE.md 6절)
    private void complete(long runId, int sequence, String resultCode) {
        try {
            runs.completeStep(runId, sequence, resultCode);
        } catch (RuntimeException e) {
            log.warn("도구 호출 결과 기록 실패 runId={} sequence={} type={}", runId, sequence,
                    e.getClass().getName());
        }
    }

    // 저장할 판단 이유: reasonSummary → 요청의 대체 문장(reason) → 도구의 기본 문장 순서
    private String reason(long runId, ToolRequest request, AgentTool tool) {
        // AI가 쓴 문장에는 고충 원문이 섞일 수 있어 버린다(CLAUDE.md 7절).
        // 고충을 다루는 도구는 항상, 그 밖의 도구는 비공개 실행과 고충 처리 실행에서 버린다
        if (!tool.keepsAiReason() || runs.handlesComplaint(runId)) {
            return tool.defaultReason();
        }
        if (hasText(request.reasonSummary())) {
            return truncate(request.reasonSummary());
        }
        if (hasText(request.fallbackReason())) {
            return truncate(request.fallbackReason());
        }
        return tool.defaultReason();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    // 글자(code point) 단위로 잘라 이모지 같은 두 칸짜리 문자가 반으로 갈리지 않게 한다. DB 길이도 이 단위다
    private static String truncate(String value) {
        if (value.codePointCount(0, value.length()) <= MAX_REASON_LENGTH) {
            return value;
        }
        return value.substring(0, value.offsetByCodePoints(0, MAX_REASON_LENGTH));
    }
}
