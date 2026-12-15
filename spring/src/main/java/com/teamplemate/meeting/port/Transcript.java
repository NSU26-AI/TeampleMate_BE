/*
 * AI 서버 POST /internal/v1/meetings/transcribe 의 응답(전사 결과). 요청 본문은 {url}이다.
 * 같은 Utterance 모양을 extract 요청에도 그대로 보낸다.
 *
 * 전사 원문이 들어 있으므로 toString은 개수만 보여 준다. RestClient가 DEBUG 로그에 객체를 찍어도 원문이 새지 않는다.
 */
package com.teamplemate.meeting.port;

import java.util.List;

public record Transcript(String engineVersion, List<Speaker> speakers, List<Utterance> utterances) {

    /** 화자 분리가 붙인 구분 코드(예: SPEAKER_00). 누구인지는 모른다. */
    public record Speaker(String key) {
    }

    /** 발언 하나. 시간은 녹음 기준 밀리초이다. */
    public record Utterance(String speakerKey, int startMs, int endMs, String text) {

        @Override
        public String toString() {
            return "Utterance[speakerKey=" + speakerKey + ", startMs=" + startMs + ", endMs=" + endMs + "]";
        }
    }

    @Override
    public String toString() {
        return "Transcript[engineVersion=" + engineVersion + ", speakers=" + (speakers == null ? 0 : speakers.size())
                + ", utterances=" + (utterances == null ? 0 : utterances.size()) + "]";
    }
}
