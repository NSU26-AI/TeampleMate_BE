/*
 * AI 서버의 POST /internal/v1/step-suggestions 를 부르는 제안 포트 구현.
 * 요청·응답 모양은 ai/app/schemas/step_suggestion.py와 같아야 한다.
 *
 * 누가 부르나: StepSuggestionService(포트를 통해).
 * 무엇을 부르나: AiServerConfig가 만든 RestClient(aiRestClient, 읽기 제한 90초).
 *
 * 글이 새지 않게: 실패하면 원인 예외를 연결하지 않고 새 예외를 던진다. HTTP·JSON 예외의 메시지에는
 * 주고받은 본문이 들어 있을 수 있기 때문이다. 로그에는 방 ID와 실패 종류만 남긴다.
 * 요청·응답 record는 toString에서 제목, 설명, 단계 문장을 숨긴다(DEBUG 로그 대비).
 */
package com.teamplemate.task.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class HttpStepSuggestionAdapter implements StepSuggestionPort {

    private static final Logger log = LoggerFactory.getLogger(HttpStepSuggestionAdapter.class);
    private static final String PATH = "/internal/v1/step-suggestions";

    private final RestClient ai;

    // 파라미터 이름이 aiRestClient라서 AiServerConfig의 같은 이름 빈이 주입된다
    public HttpStepSuggestionAdapter(RestClient aiRestClient) {
        this.ai = aiRestClient;
    }

    @Override
    public List<String> suggest(long roomId, String title, String description) {
        String failure;
        try {
            // exchange: 상태 코드를 직접 본다. 기본 동작(retrieve)은 202 같은 2xx를 모두 성공으로 처리한다.
            // ID는 문자열로 보낸다(CLAUDE.md 6절). AI 쪽은 정의하지 않은 필드를 거절한다
            Reply reply = ai.post()
                    .uri(PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new Request(Long.toString(roomId), title, description))
                    .exchange((request, response) -> response.getStatusCode().isSameCodeAs(HttpStatus.OK)
                            ? response.bodyTo(Reply.class)
                            : null);
            if (reply != null && reply.isComplete()) {
                return reply.stepTexts();
            }
            failure = "200이 아니거나 빠진 값이 있는 응답";
        } catch (RuntimeException e) {
            // 연결 실패, 시간 초과, 읽을 수 없는 본문
            failure = e.getClass().getSimpleName();
        }
        log.warn("세부 단계 제안 호출 실패 roomId={} error={}", roomId, failure);
        throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    // RestClient는 DEBUG 로그에 보내고 받는 객체의 toString()을 찍는다. record의 기본 toString은 모든 값을
    // 드러내므로 제목·설명·단계 문장을 뺀 문장으로 덮어쓴다
    private record Request(String roomId, String title, String description) {

        @Override
        public String toString() {
            return "Request[roomId=" + roomId + "]";
        }
    }

    // 응답의 modelId, promptVersion은 공개 응답에 없고 저장할 곳도 없어 읽지 않는다
    private record Reply(List<String> stepTexts) {

        boolean isComplete() {
            return stepTexts != null && stepTexts.stream().allMatch(Objects::nonNull);
        }

        @Override
        public String toString() {
            return "Reply[]";
        }
    }
}
