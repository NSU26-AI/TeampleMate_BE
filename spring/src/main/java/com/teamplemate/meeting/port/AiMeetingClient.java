/*
 * 회의 녹음 정리용 AI 서버 호출 포트(전사와 추출).
 *
 * 누가 부르나: RecordingPipeline.
 * 무엇을 부르나: 인터페이스만 있다. 구현은 HttpAiMeetingClient이고, 테스트는 FakeAiMeetingClient를 쓴다.
 * 실패하면 ApiException(DEPENDENCY_UNAVAILABLE)을 던진다. 원인 예외는 연결하지 않는다(본문 원문이 메시지에 섞일 수 있다).
 */
package com.teamplemate.meeting.port;

import java.util.List;

public interface AiMeetingClient {

    /**
     * 녹음을 변환하고 전사한다. 변환(FFmpeg)은 AI 서버 안에서 일어난다. 길어서 읽기 제한이 15분이다.
     *
     * @param url 녹음을 내려받을 presigned URL
     */
    Transcript transcribe(String url);

    /**
     * 전사에서 요약, 결정, 업무 후보를 뽑는다.
     *
     * @param memberNicknames 방 구성원 표시 이름(발언 속 호칭을 사람과 맞추는 데 쓴다)
     */
    ExtractedMinutes extract(List<Transcript.Utterance> utterances, List<String> memberNicknames);
}
