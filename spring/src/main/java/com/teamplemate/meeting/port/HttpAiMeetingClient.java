/*
 * AI 서버의 POST /internal/v1/meetings/transcribe, /extract 를 부르는 AiMeetingClient 구현.
 * 요청·응답 모양은 Task 8(AI 서버)이 구현할 계약과 같아야 한다.
 *
 * 누가 부르나: RecordingPipeline(포트를 통해).
 * 무엇을 부르나: AiServerConfig의 RestClient. 전사는 읽기 제한 15분짜리(aiMeetingRestClient),
 *              추출은 90초짜리(aiRestClient)다. 둘 다 서비스 토큰(Authorization Bearer)이 기본 헤더로 붙는다.
 *
 * 글이 새지 않게: 실패하면 원인 예외를 연결하지 않고 새 예외를 던진다. HTTP·JSON 예외의 메시지에는
 * URL(서명 포함)이나 본문이 들어 있을 수 있다. 로그에는 실패 종류만 남긴다.
 */
package com.teamplemate.meeting.port;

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
public class HttpAiMeetingClient implements AiMeetingClient {

    private static final Logger log = LoggerFactory.getLogger(HttpAiMeetingClient.class);
    private static final String TRANSCRIBE_PATH = "/internal/v1/meetings/transcribe";
    private static final String EXTRACT_PATH = "/internal/v1/meetings/extract";

    private final RestClient transcribeClient;
    private final RestClient extractClient;

    // 파라미터 이름이 빈 이름과 같아서 AiServerConfig의 해당 RestClient가 주입된다
    public HttpAiMeetingClient(RestClient aiMeetingRestClient, RestClient aiRestClient) {
        this.transcribeClient = aiMeetingRestClient;
        this.extractClient = aiRestClient;
    }

    @Override
    public Transcript transcribe(String url) {
        Transcript reply = post(transcribeClient, TRANSCRIBE_PATH, new TranscribeRequest(url), Transcript.class);
        if (reply == null || reply.speakers() == null || reply.utterances() == null) {
            throw failed("transcribe", "빠진 값이 있는 응답");
        }
        return reply;
    }

    @Override
    public ExtractedMinutes extract(List<Transcript.Utterance> utterances, List<String> memberNicknames) {
        ExtractedMinutes reply = post(extractClient, EXTRACT_PATH, new ExtractRequest(utterances, memberNicknames),
                ExtractedMinutes.class);
        if (reply == null || reply.summary() == null || reply.decisions() == null || reply.taskCandidates() == null) {
            throw failed("extract", "빠진 값이 있는 응답");
        }
        return reply;
    }

    // exchange: 상태 코드를 직접 본다. 200이 아니면 본문을 읽지 않고 null로 처리한다
    private <T> T post(RestClient client, String path, Object body, Class<T> type) {
        String stage = path.substring(path.lastIndexOf('/') + 1);
        try {
            return client.post().uri(path).contentType(MediaType.APPLICATION_JSON).body(body)
                    .exchange((request, response) -> response.getStatusCode().isSameCodeAs(HttpStatus.OK)
                            ? response.bodyTo(type)
                            : null);
        } catch (RuntimeException e) {
            // 연결 실패, 시간 초과, 읽을 수 없는 본문
            throw failed(stage, e.getClass().getSimpleName());
        }
    }

    private static ApiException failed(String stage, String reason) {
        log.warn("회의 정리 AI 호출 실패 stage={} reason={}", stage, reason);
        return new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    // presigned URL은 비밀이다. DEBUG 로그에 객체가 찍혀도 새지 않게 toString을 덮어쓴다
    private record TranscribeRequest(String url) {

        @Override
        public String toString() {
            return "TranscribeRequest[url=(숨김)]";
        }
    }

    private record ExtractRequest(List<Transcript.Utterance> utterances, List<String> memberNicknames) {

        @Override
        public String toString() {
            return "ExtractRequest[utterances=" + utterances.size() + "]";
        }
    }
}
