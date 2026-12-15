/*
 * AI 서버의 POST /internal/v1/embeddings 를 부르는 EmbeddingClient 구현.
 * 계약(Task 8): 요청 {texts:[str]} -> 응답 {model:str, vectors:[[float]]}. 순서와 개수가 같다.
 * 모델이 설정되지 않은 AI 서버는 503을 준다.
 *
 * 누가 부르나: MemoryIndexService(색인), MemorySearchService(질의).
 * 무엇을 부르나: AiServerConfig의 aiRestClient(서비스 토큰이 기본 헤더로 붙는다).
 *
 * 글이 새지 않게: 실패하면 원인 예외를 연결하지 않고 새 예외를 던진다. HTTP·JSON 예외 메시지에 본문이 들어 있을 수 있다.
 * 로그에는 실패 종류만 남긴다.
 */
package com.teamplemate.meeting.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class HttpEmbeddingClient implements EmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(HttpEmbeddingClient.class);
    private static final String PATH = "/internal/v1/embeddings";

    private final RestClient client;

    // 파라미터 이름이 빈 이름과 같아서 AiServerConfig의 aiRestClient가 주입된다
    public HttpEmbeddingClient(RestClient aiRestClient) {
        this.client = aiRestClient;
    }

    @Override
    public Embeddings embed(List<String> texts) {
        if (texts.isEmpty()) {
            // 보낼 문장이 없으면 AI 서버를 부르지 않는다
            return new Embeddings(null, List.of());
        }
        Reply reply;
        try {
            // exchange: 상태 코드를 직접 본다. 200이 아니면 본문을 읽지 않고 null로 처리한다
            reply = client.post().uri(PATH).contentType(MediaType.APPLICATION_JSON).body(new Request(texts))
                    .exchange((request, response) -> response.getStatusCode().isSameCodeAs(HttpStatus.OK)
                            ? response.bodyTo(Reply.class)
                            : null);
        } catch (RuntimeException e) {
            // 연결 실패, 시간 초과, 읽을 수 없는 본문
            throw failed(e.getClass().getSimpleName());
        }
        if (reply == null || reply.model() == null || reply.model().isBlank() || reply.vectors() == null
                || reply.vectors().size() != texts.size()) {
            throw failed("빠졌거나 개수가 다른 응답");
        }
        List<float[]> vectors = new ArrayList<>();
        for (List<Double> raw : reply.vectors()) {
            if (raw == null || raw.isEmpty() || raw.stream().anyMatch(v -> v == null || !Double.isFinite(v))) {
                throw failed("비었거나 숫자가 아닌 벡터");
            }
            float[] vector = new float[raw.size()];
            for (int i = 0; i < vector.length; i++) {
                vector[i] = raw.get(i).floatValue();
            }
            vectors.add(vector);
        }
        return new Embeddings(reply.model(), vectors);
    }

    private static ApiException failed(String reason) {
        log.warn("임베딩 AI 호출 실패 reason={}", reason);
        return new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    private record Request(List<String> texts) {

        // 문장은 회의 원문이다. DEBUG 로그에 객체가 찍혀도 새지 않게 개수만 보인다
        @Override
        public String toString() {
            return "Request[texts=" + texts.size() + "]";
        }
    }

    private record Reply(String model, List<List<Double>> vectors) {
    }
}
