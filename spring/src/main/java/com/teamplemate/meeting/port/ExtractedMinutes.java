/*
 * AI 서버 POST /internal/v1/meetings/extract 의 응답(요약, 결정, 업무 후보).
 * 발언 번호(sourceUtteranceIndexes)는 요청한 utterances 배열의 0-기반 위치다. DB id로 바꾸는 일은 MinutesDraftWriter가 한다.
 *
 * 요약과 결정 문장에 회의 내용이 들어 있으므로 toString은 개수만 보여 준다.
 */
package com.teamplemate.meeting.port;

import java.util.List;

public record ExtractedMinutes(String summary, List<Decision> decisions, List<TaskCandidate> taskCandidates) {

    /** @param status DECIDED 또는 DEFERRED */
    public record Decision(String text, String status, List<Integer> sourceUtteranceIndexes) {

        @Override
        public String toString() {
            return "Decision[status=" + status + "]";
        }
    }

    /**
     * 확정 전 업무 후보. 마감일은 YYYY-MM-DD 문자열, 모르면 null이다.
     * volunteerSpeakerKey는 자원한 화자의 구분 코드이며 팀원과의 연결은 화자 매핑(A053) 뒤에 한다.
     */
    public record TaskCandidate(String candidateKey, String title, String description, String volunteerSpeakerKey,
            String dueAt, List<String> requiredSkills, Integer estimatedMinutes, List<String> stepTexts,
            List<Integer> sourceUtteranceIndexes) {

        @Override
        public String toString() {
            return "TaskCandidate[candidateKey=" + candidateKey + "]";
        }
    }

    @Override
    public String toString() {
        return "ExtractedMinutes[decisions=" + (decisions == null ? 0 : decisions.size()) + ", taskCandidates="
                + (taskCandidates == null ? 0 : taskCandidates.size()) + "]";
    }
}
