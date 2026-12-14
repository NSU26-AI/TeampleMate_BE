/*
 * AI가 쓴 고충 요약을 저장해도 되는지 판단한다. 요약은 에이전트의 입력이 되므로
 * 팀원 이름이나 원문이 섞이면 안 된다(CLAUDE.md 7절).
 *
 * 누가 부르나: ComplaintClassificationService.
 * 무엇을 부르나: 이름 검사는 RuleProposalPolicy에 맡긴다. DB와 외부 서비스에 의존하지 않는다.
 */
package com.teamplemate.complaint.service;

import com.teamplemate.complaint.entity.ComplaintCategory;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class ComplaintSummaryPolicy {

    // 요약이 원문과 연속으로 이만큼 겹치면 원문을 옮겨 적은 것으로 본다
    private static final int COPY_LENGTH = 10;

    private final RuleProposalPolicy names;

    public ComplaintSummaryPolicy(RuleProposalPolicy names) {
        this.names = names;
    }

    /**
     * @return 문제가 없으면 summary 그대로, 팀원 이름이 있거나 원문을 옮겨 적었으면 유형 기본 문장
     */
    public String safeSummary(ComplaintCategory category, String summary, String rawText, List<String> memberNames) {
        if (names.containsMemberName(List.of(summary), memberNames) || copiesRaw(summary, rawText)) {
            return defaultSentence(category);
        }
        return summary;
    }

    /** AI가 쓴 글 대신 저장하는 유형별 고정 문장. */
    public String defaultSentence(ComplaintCategory category) {
        return switch (category) {
            case ATTENDANCE -> "회의 지각·불참에 대한 고충";
            case DELAY -> "맡은 일의 지연에 대한 고충";
            case WORKLOAD -> "업무 분담에 대한 고충";
            case NO_RESPONSE -> "연락에 답이 없는 것에 대한 고충";
            case UNVERIFIABLE -> "기록으로 확인하기 어려운 고충";
        };
    }

    // 원문 전체가 요약에 들어 있거나, 요약 안의 어느 연속 10자가 원문에도 그대로 있으면 true
    private static boolean copiesRaw(String summary, String rawText) {
        // 10자보다 짧은 원문은 아래 10자 비교에 걸리지 않으므로 통째로 들어 있는지 먼저 본다.
        // 공백·줄바꿈만 바꿔 옮겨 적은 것도 같게 본다. 빈 원문은 모든 요약에 "포함"되므로 뺀다
        String raw = normalizeSpaces(rawText);
        if (!raw.isEmpty() && normalizeSpaces(summary).contains(raw)) {
            return true;
        }
        for (int start = 0; start + COPY_LENGTH <= summary.length(); start++) {
            if (rawText.contains(summary.substring(start, start + COPY_LENGTH))) {
                return true;
            }
        }
        return false;
    }

    // 앞뒤 공백을 없애고, 이어진 공백·줄바꿈을 한 칸으로 줄인다. (?U)는 전각 공백 같은 유니코드 공백까지 잡는다
    private static String normalizeSpaces(String value) {
        return value.replaceAll("(?U)\\s+", " ").strip();
    }
}
