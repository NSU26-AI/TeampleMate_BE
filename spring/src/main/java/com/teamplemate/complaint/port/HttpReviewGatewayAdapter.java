/*
 * AI 서버의 POST /internal/v1/reviews 를 부르는 검토 포트 구현.
 * 요청·응답 모양은 ai/app/schemas/review.py(ReviewRequest, ReviewResponse)와 같아야 한다.
 *
 * 누가 부르나: ProposalReviewService(포트를 통해).
 * 무엇을 부르나: AiServerConfig가 만든 RestClient.
 *
 * 실패하면 원인 예외를 연결하지 않고 새 예외를 던진다. HTTP·JSON 예외의 메시지에는 주고받은 본문(초안,
 * 팀원 이름)이 들어 있을 수 있다. 로그에는 제안 ID와 실패 종류만 남기고, 요청·응답 record는 toString에서
 * 본문을 숨긴다(DEBUG 로그 대비, CLAUDE.md 7절).
 */
package com.teamplemate.complaint.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class HttpReviewGatewayAdapter implements ReviewGatewayPort {

    private static final Logger log = LoggerFactory.getLogger(HttpReviewGatewayAdapter.class);
    private static final String PATH = "/internal/v1/reviews";

    private final RestClient ai;

    public HttpReviewGatewayAdapter(RestClient aiRestClient) {
        this.ai = aiRestClient;
    }

    @Override
    public Verdict review(long roomId, long proposalId, int version, String text, List<String> options,
            List<String> memberNames, List<String> evidence) {
        String failure;
        try {
            // exchange: 상태 코드를 직접 본다. 200만 성공이고 202 같은 다른 2xx도 실패다.
            // ID는 문자열로 보낸다(CLAUDE.md 6절)
            Reply reply = ai.post()
                    .uri(PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new Request(Long.toString(roomId), Long.toString(proposalId), version, text, options,
                            memberNames, evidence))
                    .exchange((request, response) -> response.getStatusCode().isSameCodeAs(HttpStatus.OK)
                            ? response.bodyTo(Reply.class)
                            : null);
            if (reply != null && reply.passed() != null && reply.failureReasons() != null) {
                return new Verdict(reply.passed(), reply.failureReasons());
            }
            failure = "200이 아니거나 빠진 값이 있는 응답";
        } catch (RuntimeException e) {
            // 연결 실패, 시간 초과, 읽을 수 없는 본문
            failure = e.getClass().getSimpleName();
        }
        log.warn("규칙 초안 검토 호출 실패 proposalId={} error={}", proposalId, failure);
        throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    private record Request(String roomId, String proposalId, int proposalVersion, String text, List<String> options,
            List<String> memberNames, List<String> evidence) {

        @Override
        public String toString() {
            return "Request[roomId=" + roomId + ", proposalId=" + proposalId + ", version=" + proposalVersion + "]";
        }
    }

    // modelId, promptVersion은 저장할 곳이 없어 읽지 않는다. passed를 Boolean으로 받는 이유: 값이 빠지면 실패로 본다
    private record Reply(Boolean passed, List<String> failureReasons) {

        // failureReasons는 아직 검증 전의 글이라 로그에 찍지 않는다
        @Override
        public String toString() {
            return "Reply[passed=" + passed + "]";
        }
    }
}
