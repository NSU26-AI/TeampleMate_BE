/*
 * HttpAiMeetingClient 계약 검증(서버 없이 MockRestServiceServer로). 막으려는 잘못:
 *  - 경로, 서비스 토큰 헤더, 요청 필드명이 AI 서버(Task 8) 계약과 어긋나는 것
 *  - AI 서버가 200이 아니거나 필수 필드가 빠진 응답을 줬는데 정상으로 처리해 NullPointerException이 나는 것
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

class HttpAiMeetingClientTest {

    private MockRestServiceServer server;
    private HttpAiMeetingClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://ai.test")
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer svc-token");
        server = MockRestServiceServer.bindTo(builder).build();
        RestClient rest = builder.build();
        client = new HttpAiMeetingClient(rest, rest);
    }

    @Test
    @DisplayName("전사: 경로, Bearer 헤더, 요청 필드 url을 지키고 응답을 Transcript로 읽는다")
    void transcribeContract() {
        server.expect(requestTo("http://ai.test/internal/v1/meetings/transcribe"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer svc-token"))
                .andExpect(jsonPath("$.url").value("https://r2.example/x"))
                .andRespond(withSuccess("{\"engineVersion\":\"e1\",\"speakers\":[{\"key\":\"SPEAKER_00\"}],"
                        + "\"utterances\":[{\"speakerKey\":\"SPEAKER_00\",\"startMs\":0,\"endMs\":10,\"text\":\"안녕\"}]}",
                        MediaType.APPLICATION_JSON));

        Transcript transcript = client.transcribe("https://r2.example/x");

        assertThat(transcript.engineVersion()).isEqualTo("e1");
        assertThat(transcript.utterances()).hasSize(1);
        server.verify();
    }

    @Test
    @DisplayName("추출: 경로, Bearer 헤더, 요청 필드 utterances와 memberNicknames를 지키고 응답을 읽는다")
    void extractContract() {
        server.expect(requestTo("http://ai.test/internal/v1/meetings/extract"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer svc-token"))
                .andExpect(jsonPath("$.utterances[0].speakerKey").value("SPEAKER_00"))
                .andExpect(jsonPath("$.utterances[0].text").value("안녕"))
                .andExpect(jsonPath("$.memberNicknames[0]").value("나영"))
                .andRespond(withSuccess("{\"summary\":\"요약\",\"decisions\":[],\"taskCandidates\":[]}",
                        MediaType.APPLICATION_JSON));

        ExtractedMinutes minutes = client.extract(List.of(new Transcript.Utterance("SPEAKER_00", 0, 10, "안녕")),
                List.of("나영"));

        assertThat(minutes.summary()).isEqualTo("요약");
        server.verify();
    }

    @Test
    @DisplayName("200이 아닌 응답은 DEPENDENCY_UNAVAILABLE")
    void nonOkIsUnavailable() {
        server.expect(requestTo("http://ai.test/internal/v1/meetings/transcribe"))
                .andRespond(withStatus(HttpStatus.BAD_GATEWAY));
        server.expect(requestTo("http://ai.test/internal/v1/meetings/extract"))
                .andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY));

        assertUnavailable(() -> client.transcribe("u"));
        assertUnavailable(() -> client.extract(List.of(), List.of()));
    }

    @Test
    @DisplayName("필수 필드가 빠진 200 응답도 DEPENDENCY_UNAVAILABLE")
    void missingFieldsAreUnavailable() {
        server.expect(requestTo("http://ai.test/internal/v1/meetings/transcribe"))
                .andRespond(withSuccess("{\"engineVersion\":\"e1\",\"speakers\":[]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://ai.test/internal/v1/meetings/extract"))
                .andRespond(withSuccess("{\"summary\":\"요약\",\"decisions\":[]}", MediaType.APPLICATION_JSON));

        assertUnavailable(() -> client.transcribe("u"));
        assertUnavailable(() -> client.extract(List.of(), List.of()));
    }

    private static void assertUnavailable(Runnable call) {
        assertThatThrownBy(call::run).isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
    }
}
