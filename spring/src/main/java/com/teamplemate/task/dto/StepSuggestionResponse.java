/*
 * A060 세부 단계 제안의 응답 본문(openapi Operation60Response). 저장되지 않은 제안이라 ID가 없다.
 * openapi가 additionalProperties:false이므로 AI 서버의 modelId, promptVersion은 담지 않는다.
 */
package com.teamplemate.task.dto;

import java.util.List;

/** @param stepTexts 제안하는 단계 문장(순서대로) */
public record StepSuggestionResponse(List<String> stepTexts) {

    // Spring MVC의 DEBUG 로그가 쓰는 본문의 toString()을 찍는다. 단계 문장은 로그에 남기지 않는다
    @Override
    public String toString() {
        return "StepSuggestionResponse[]";
    }
}
