/*
 * A060 세부 단계 제안 유스케이스. AI의 답을 저장 가능한 모양으로 정리해 돌려준다. 아무것도 저장하지 않는다.
 *
 * 누가 부르나: TaskStepSuggestionController(방 구성원 확인 뒤).
 * 무엇을 부르나: StepSuggestionPort.
 *
 * @Transactional을 붙이지 않는다. DB를 쓰지 않고, AI 응답을 기다리는 동안(최대 90초) DB 연결을 잡으면 안 된다.
 */
package com.teamplemate.task.service;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.task.port.StepSuggestionPort;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class StepSuggestionService {

    private final StepSuggestionPort suggestions;

    public StepSuggestionService(StepSuggestionPort suggestions) {
        this.suggestions = suggestions;
    }

    /**
     * @param roomId      요청한 방
     * @param title       할 일 제목(길이 검증은 요청 DTO가 한다)
     * @param description 할 일 설명. 없으면 null
     * @return 앞뒤 공백을 지우고 빈 값·중복·500자 초과를 뺀 단계 문장. 순서는 AI가 준 그대로이고 1개 이상이다
     * @throws ApiException DEPENDENCY_UNAVAILABLE: AI 호출이 실패했거나 남는 단계가 없을 때
     *         (빈 배열을 정상 답으로 주지 않는다)
     */
    public List<String> suggest(long roomId, String title, String description) {
        // 사람이 확인한 뒤 A056·A061로 저장하므로 그 API들이 받는 길이(1~500자)에 맞춘다.
        // 500자를 넘는 문장은 잘라 쓰면 뜻이 달라질 수 있어 뺀다
        List<String> stepTexts = suggestions.suggest(roomId, title, description).stream()
                .map(String::strip)
                .filter(text -> !text.isEmpty() && text.length() <= TaskCreationService.MAX_STEP_TEXT_LENGTH)
                .distinct()
                .toList();
        if (stepTexts.isEmpty()) {
            throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        return stepTexts;
    }
}
