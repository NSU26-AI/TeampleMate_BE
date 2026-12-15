/*
 * openapi Minutes. 회의록 본문, 결정, 화자, 확정 전 업무 후보.
 * 엔티티를 직렬화하지 않고 값만 옮긴다. 업무 후보는 jsonb(Map 목록)를 DTO로 바꾼다.
 */
package com.teamplemate.meeting.dto;

import com.teamplemate.meeting.entity.Decision;
import com.teamplemate.meeting.entity.MeetingMinutes;
import com.teamplemate.meeting.entity.MeetingSpeaker;
import java.util.List;
import java.util.Map;

public record MinutesResponse(String id, int version, String state, String summary,
        List<DecisionResponse> decisions, List<SpeakerResponse> speakers, List<TaskCandidateResponse> taskCandidates) {

    public static MinutesResponse of(MeetingMinutes minutes, List<Decision> decisions,
            List<MeetingSpeaker> speakers) {
        return new MinutesResponse(String.valueOf(minutes.getId()), minutes.getVersion(),
                minutes.getState().name(), minutes.getSummary(),
                decisions.stream().map(DecisionResponse::of).toList(),
                speakers.stream().map(SpeakerResponse::of).toList(),
                minutes.getTaskCandidates().stream().map(TaskCandidateResponse::of).toList());
    }

    /** openapi Decision. conflictsWithId는 충돌 결정이 없으면 null이다. */
    public record DecisionResponse(String id, String text, String status, List<String> sourceUtteranceIds,
            String conflictsWithId) {

        static DecisionResponse of(Decision d) {
            return new DecisionResponse(String.valueOf(d.getId()), d.getText(), d.getStatus().name(),
                    d.getSourceUtteranceIds().stream().map(String::valueOf).toList(),
                    d.getConflictsWithId() == null ? null : String.valueOf(d.getConflictsWithId()));
        }
    }

    /**
     * Minutes.taskCandidates의 한 항목. openapi는 dueAt·estimatedMinutes를 null 불가로 정의하지만,
     * AI가 값을 정하지 못한 후보를 만들어 두므로 이 응답은 null을 그대로 내려준다(보고서 "openapi와 다른 점").
     */
    public record TaskCandidateResponse(String candidateKey, String existingTaskId, String title,
            String description, String volunteerMemberId, String dueAt, List<String> requiredSkills,
            Integer estimatedMinutes, List<String> stepTexts, List<String> rubricItemIds) {

        static TaskCandidateResponse of(Map<String, Object> m) {
            return new TaskCandidateResponse(text(m.get("candidateKey")), text(m.get("existingTaskId")),
                    text(m.get("title")), text(m.get("description")), text(m.get("volunteerMemberId")),
                    text(m.get("dueAt")), texts(m.get("requiredSkills")),
                    m.get("estimatedMinutes") instanceof Number n ? n.intValue() : null,
                    texts(m.get("stepTexts")), texts(m.get("rubricItemIds")));
        }

        // jsonb에서 읽은 값은 문자열이나 숫자일 수 있어 ID 필드도 문자열로 통일한다. null은 null로 둔다
        private static String text(Object value) {
            return value == null ? null : String.valueOf(value);
        }

        private static List<String> texts(Object value) {
            return value instanceof List<?> list ? list.stream().map(String::valueOf).toList() : List.of();
        }
    }
}
