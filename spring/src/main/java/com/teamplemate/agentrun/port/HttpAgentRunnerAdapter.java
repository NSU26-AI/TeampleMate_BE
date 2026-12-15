/*
 * AI 서버의 POST /internal/v1/runs 와 /internal/v1/runs/{runId}/resume 을 부르는 실행 포트 구현.
 *
 * 누가 부르나: 실행 워커(포트를 통해). 무엇을 부르나: AiServerConfig가 만든 aiRunRestClient(읽기 제한 300초).
 *
 * 응답 stopReason 중 COMPLETED, TOOL_BUDGET_EXCEEDED, TOOL_RESULT_UNKNOWN, INTERRUPTED만 같은 이름의
 * RunOutcome으로 옮긴다. ERROR를 포함한 그 밖의 값, 빈 본문, 필드 누락은 모두 실패로 본다(알 수 없는 결과를 성공으로
 * 처리하지 않기 위해).
 *
 * 실패하면 원인 예외를 연결하지 않고 새 예외를 던진다. HTTP·JSON 예외 메시지에 context(답장 글 등)가
 * 들어 있을 수 있기 때문이다. 로그에는 실행 ID와 실패 종류(상태 코드 숫자 또는 예외 클래스 이름)만 남기고, 요청·응답 record는 toString에서
 * 본문을 숨긴다(CLAUDE.md 7절).
 */
package com.teamplemate.agentrun.port;

import com.teamplemate.agentrun.service.RunLaunch;
import com.teamplemate.agentrun.service.RunOutcome;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class HttpAgentRunnerAdapter implements AgentRunnerPort {

    private static final Logger log = LoggerFactory.getLogger(HttpAgentRunnerAdapter.class);
    private static final String PATH = "/internal/v1/runs";
    private static final String RESUME_PATH = PATH + "/{runId}/resume";

    private final RestClient ai;

    // @Qualifier: RestClient 빈이 둘이라 실행용(읽기 제한이 긴 것)을 이름으로 고른다
    public HttpAgentRunnerAdapter(@Qualifier("aiRunRestClient") RestClient aiRunRestClient) {
        this.ai = aiRunRestClient;
    }

    @Override
    public RunResult run(RunLaunch launch) {
        return call(launch, PATH);
    }

    @Override
    public RunResult resume(RunLaunch launch) {
        return call(launch, RESUME_PATH, launch.runId());
    }

    // 시작과 재개는 경로만 다르다. 본문, 성공 판정, 실패 처리, 로그 규칙을 여기서 함께 지킨다
    private RunResult call(RunLaunch launch, String path, Object... pathVariables) {
        // 로그에 남길 실패 설명. 상태 코드 숫자나 예외 클래스 이름만 담는다(본문·메시지는 값이 섞일 수 있어 제외)
        String failure;
        try {
            // exchange 안에서 비정상 상태 코드를 여기에 적어 둔다(람다가 바깥 변수를 바꿀 수 없어 배열을 쓴다)
            String[] statusFailure = new String[1];
            // exchange: 상태 코드를 직접 본다. 200만 성공이고 202 같은 다른 2xx도 실패다.
            Reply reply = ai.post()
                    .uri(path, pathVariables)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Request.from(launch))
                    .exchange((request, response) -> {
                        if (response.getStatusCode().isSameCodeAs(HttpStatus.OK)) {
                            return response.bodyTo(Reply.class);
                        }
                        // 401(토큰), 422(요청 거절), 503(AI 서버 불가)을 구분할 수 있게 숫자만 남기고 본문은 읽지 않는다
                        statusFailure[0] = "status=" + response.getStatusCode().value();
                        return null;
                    });
            RunOutcome outcome = reply == null ? null : toOutcome(reply.stopReason());
            if (outcome != null) {
                return new RunResult(outcome);
            }
            failure = statusFailure[0] != null ? statusFailure[0] : "200이지만 알 수 없는 응답";
        } catch (RuntimeException e) {
            // 연결 실패, 시간 초과, 읽을 수 없는 본문
            failure = e.getClass().getSimpleName();
        }
        log.warn("에이전트 실행 호출 실패 runId={} error={}", launch.runId(), failure);
        throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    // 허용한 4종만 옮기고 나머지(null, ERROR, 모르는 값)는 null을 돌려 실패로 처리한다
    private static RunOutcome toOutcome(String stopReason) {
        if (stopReason == null) {
            return null;
        }
        return switch (stopReason) {
            case "COMPLETED" -> RunOutcome.COMPLETED;
            case "TOOL_BUDGET_EXCEEDED" -> RunOutcome.TOOL_BUDGET_EXCEEDED;
            case "TOOL_RESULT_UNKNOWN" -> RunOutcome.TOOL_RESULT_UNKNOWN;
            case "INTERRUPTED" -> RunOutcome.INTERRUPTED;
            default -> null;
        };
    }

    // ID는 문자열로 보낸다(CLAUDE.md 6절). privateMemberId는 TEAM이면 null
    private record Request(String runId, String roomId, String trigger, String triggerKey, String visibility,
            String privateMemberId, String threadId, Map<String, String> context) {

        static Request from(RunLaunch l) {
            return new Request(Long.toString(l.runId()), Long.toString(l.roomId()), l.trigger().name(),
                    l.triggerKey(), l.visibility().name(),
                    l.privateMemberId() == null ? null : Long.toString(l.privateMemberId()), l.threadId(),
                    l.context());
        }

        // context에는 답장 글 같은 본문이 들어 있어 찍지 않는다
        @Override
        public String toString() {
            return "Request[runId=" + runId + ", roomId=" + roomId + "]";
        }
    }

    // modelId, promptVersion은 저장할 곳이 없어 읽지 않는다
    private record Reply(String stopReason) {
    }
}
