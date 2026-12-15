/*
 * HttpEmbeddingClient 계약 검증(서버 없이 MockRestServiceServer로). 막으려는 잘못:
 *  - 경로, 서비스 토큰 헤더, 요청 필드명(texts)이 AI 서버 계약과 어긋나는 것
 *  - 응답 벡터 개수가 요청 문장 수와 다른데, 또는 모델 이름이 없는데 정상으로 저장하는 것
 *  - AI 서버가 503이거나 연결에 실패했을 때 DEPENDENCY_UNAVAILABLE이 아닌 다른 오류가 나가는 것
 */
package com.teamplemate.meeting.port;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class HttpEmbeddingClientTest {

    private MockRestServiceServer server;
    private HttpEmbeddingClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://ai.test")
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer svc-token");
        server = MockRestServiceServer.bindTo(builder).build();
        client = new HttpEmbeddingClient(builder.build());
    }

    @Test
    @DisplayName("경로, Bearer 헤더, 요청 필드 texts를 지키고 모델과 벡터를 읽는다")
    void contract() {
        server.expect(requestTo("http://ai.test/internal/v1/embeddings"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer svc-token"))
                .andExpect(jsonPath("$.texts[0]").value("가"))
                .andExpect(jsonPath("$.texts[1]").value("나"))
                .andRespond(withSuccess("{\"model\":\"m1\",\"vectors\":[[0.5,1],[0,0.25]]}",
                        MediaType.APPLICATION_JSON));

        Embeddings result = client.embed(List.of("가", "나"));

        assertThat(result.model()).isEqualTo("m1");
        assertThat(result.vectors()).hasSize(2);
        assertThat(result.vectors().get(0)).containsExactly(0.5f, 1f);
        server.verify();
    }

    @Test
    @DisplayName("문장이 없으면 AI 서버를 부르지 않고 빈 결과를 돌려준다")
    void emptyInputSkipsCall() {
        Embeddings result = client.embed(List.of());

        assertThat(result.vectors()).isEmpty();
        server.verify();
    }

    @Test
    @DisplayName("벡터 개수가 다르거나 모델이 없거나 벡터가 비면 DEPENDENCY_UNAVAILABLE")
    void malformedReplies() {
        for (String reply : List.of(
                "{\"model\":\"m1\",\"vectors\":[[1]]}",
                "{\"vectors\":[[1],[2]]}",
                "{\"model\":\"\",\"vectors\":[[1],[2]]}",
                "{\"model\":\"m1\",\"vectors\":[[1],[]]}",
                "{\"model\":\"m1\"}")) {
            // 응답마다 새 기대를 건다(MockRestServiceServer는 기대 하나에 요청 하나만 받는다)
            server.reset();
            server.expect(requestTo("http://ai.test/internal/v1/embeddings"))
                    .andRespond(withSuccess(reply, MediaType.APPLICATION_JSON));

            assertThatThrownBy(() -> client.embed(List.of("가", "나"))).isInstanceOf(ApiException.class)
                    .extracting(e -> ((ApiException) e).code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }

    @Test
    @DisplayName("AI 서버가 503(모델 미설정)이거나 연결이 끊기면 DEPENDENCY_UNAVAILABLE")
    void unavailable() {
        server.expect(requestTo("http://ai.test/internal/v1/embeddings"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        assertThatThrownBy(() -> client.embed(List.of("가"))).isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }
}
