/*
 * AI 서버의 POST /internal/v1/complaint-classifications 를 부르는 분류 포트 구현.
 * 요청·응답 모양은 ai/app/schemas/classification.py와 같아야 한다.
 *
 * 누가 부르나: ComplaintClassificationService(포트를 통해).
 * 무엇을 부르나: AiServerConfig가 만든 RestClient.
 *
 * 원문이 새지 않게: 실패하면 원인 예외를 연결하지 않고 새 예외를 던진다. HTTP·JSON 예외의 메시지에는
 * 주고받은 본문이 들어 있을 수 있기 때문이다(CLAUDE.md 7절). 로그에는 고충 ID와 실패 종류만 남긴다.
 * 요청·응답 record는 toString에서 원문과 요약을 숨긴다(DEBUG 로그 대비).
 */
package com.teamplemate.complaint.port;

import com.teamplemate.complaint.entity.ComplaintCategory;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class HttpComplaintClassifierAdapter implements ComplaintClassifierPort {

    private static final Logger log = LoggerFactory.getLogger(HttpComplaintClassifierAdapter.class);
    private static final String PATH = "/internal/v1/complaint-classifications";

    private final RestClient ai;

    public HttpComplaintClassifierAdapter(RestClient aiRestClient) {
        this.ai = aiRestClient;
    }

    @Override
    public Classification classify(long roomId, long complaintId, String text) {
        String failure;
        try {
            // exchange: 상태 코드를 직접 본다. 기본 동작(retrieve)은 202 같은 2xx를 모두 성공으로 처리한다.
            // ID는 문자열로 보낸다(CLAUDE.md 6절). AI 쪽은 정의하지 않은 필드를 거절한다
            Reply reply = ai.post()
                    .uri(PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new Request(Long.toString(roomId), Long.toString(complaintId), text))
                    .exchange((request, response) -> response.getStatusCode().isSameCodeAs(HttpStatus.OK)
                            ? response.bodyTo(Reply.class)
                            : null);
            if (reply != null && reply.isComplete()) {
                return new Classification(ComplaintCategory.valueOf(reply.category()), reply.summary(),
                        reply.serious());
            }
            failure = "200이 아니거나 빠진 값이 있는 응답";
        } catch (RuntimeException e) {
            // 연결 실패, 시간 초과, 읽을 수 없는 본문, 모르는 유형
            failure = e.getClass().getSimpleName();
        }
        log.warn("고충 분류 호출 실패 complaintId={} error={}", complaintId, failure);
        throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    // RestClient는 DEBUG 로그에 보내고 받는 객체의 toString()을 찍는다. record의 기본 toString은 모든 값을
    // 드러내므로 원문(text)과 요약(summary)을 뺀 문장으로 덮어쓴다(CLAUDE.md 7절)
    private record Request(String roomId, String complaintId, String text) {

        @Override
        public String toString() {
            return "Request[roomId=" + roomId + ", complaintId=" + complaintId + "]";
        }
    }

    // 응답의 modelId, promptVersion은 저장할 곳이 없어 읽지 않는다.
    // serious를 Boolean으로 받는 이유: boolean이면 값이 빠졌을 때 "심각하지 않음"으로 읽힐 수 있다
    private record Reply(String category, String summary, Boolean serious) {

        boolean isComplete() {
            return category != null && summary != null && !summary.isBlank() && serious != null;
        }

        @Override
        public String toString() {
            return "Reply[category=" + category + ", serious=" + serious + "]";
        }
    }
}
