/*
 * 테스트용 AiMeetingClient. AI 서버를 부르지 않고 미리 정한 전사·추출 결과를 돌려준다.
 * 예외를 던지게 해서 AI 장애도 흉내 낸다. 받은 요청(전사 URL, 발언 수)은 기록한다.
 */
package com.teamplemate.meeting.port;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public final class FakeAiMeetingClient implements AiMeetingClient {

    /** 전사 결과에 들어가는 발언 원문. 로그에 새지 않는지 확인하는 테스트가 이 문장을 찾는다. */
    public static final String SECRET_TEXT = "비밀 발언 내용 가나다";

    private volatile Transcript transcript = defaultTranscript();
    private volatile ExtractedMinutes extracted = defaultExtracted();
    private volatile RuntimeException transcribeFailure;
    private volatile RuntimeException extractFailure;
    public final List<String> transcribeUrls = new CopyOnWriteArrayList<>();
    public final List<List<String>> extractNicknames = new CopyOnWriteArrayList<>();

    public static Transcript defaultTranscript() {
        return new Transcript("fake-stt-1",
                List.of(new Transcript.Speaker("SPEAKER_00"), new Transcript.Speaker("SPEAKER_01")),
                List.of(new Transcript.Utterance("SPEAKER_00", 0, 1000, SECRET_TEXT),
                        new Transcript.Utterance("SPEAKER_01", 1000, 2000, "두 번째 발언"),
                        new Transcript.Utterance("SPEAKER_00", 2000, 3000, "세 번째 발언")));
    }

    public static ExtractedMinutes defaultExtracted() {
        return new ExtractedMinutes("회의 요약",
                List.of(new ExtractedMinutes.Decision("발표는 나영이 한다", "DECIDED", List.of(0, 2)),
                        new ExtractedMinutes.Decision("자료 조사 범위는 다음에", "DEFERRED", List.of(1, 99, -1))),
                List.of(new ExtractedMinutes.TaskCandidate("c1", "발표 자료 만들기", null, "SPEAKER_00",
                        "2026-12-20", List.of("ppt"), 120, List.of("초안", "검토"), List.of(0))));
    }

    public void setTranscript(Transcript value) {
        transcript = value;
    }

    public void setExtracted(ExtractedMinutes value) {
        extracted = value;
    }

    public void failTranscribe(RuntimeException e) {
        transcribeFailure = e;
    }

    public void failExtract(RuntimeException e) {
        extractFailure = e;
    }

    @Override
    public Transcript transcribe(String url) {
        transcribeUrls.add(url);
        if (transcribeFailure != null) {
            throw transcribeFailure;
        }
        return transcript;
    }

    @Override
    public ExtractedMinutes extract(List<Transcript.Utterance> utterances, List<String> memberNicknames) {
        extractNicknames.add(new ArrayList<>(memberNicknames));
        if (extractFailure != null) {
            throw extractFailure;
        }
        return extracted;
    }

    public void clear() {
        transcript = defaultTranscript();
        extracted = defaultExtracted();
        transcribeFailure = null;
        extractFailure = null;
        transcribeUrls.clear();
        extractNicknames.clear();
    }
}
