/*
 * 할 일 제목·설명으로 세부 단계를 제안받는 포트(A060). 모델 호출은 AI 서버(FastAPI)가 한다.
 *
 * 누가 부르나: StepSuggestionService.
 * 무엇을 부르나: HttpStepSuggestionAdapter가 AI 서버를 부르고, 테스트는 Fake로 바꿔 끼운다.
 */
package com.teamplemate.task.port;

import java.util.List;

/** 세부 단계 제안을 받아 오는 포트. */
public interface StepSuggestionPort {

    /**
     * @param roomId      요청한 방(AI 서버의 로그용)
     * @param title       할 일 제목
     * @param description 할 일 설명. 없으면 null
     * @return 모델이 낸 단계 문장 그대로. 길이·중복 정리는 부르는 쪽이 한다
     * @throws com.teamplemate.shared.error.ApiException DEPENDENCY_UNAVAILABLE: AI 서버를 쓸 수 없거나
     *         응답을 읽을 수 없을 때. 원인 예외는 연결하지 않는다
     */
    List<String> suggest(long roomId, String title, String description);
}
