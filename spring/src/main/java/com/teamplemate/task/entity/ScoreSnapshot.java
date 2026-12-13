/*
 * 담당을 제안한 시점의 배분 점수와 근거(ERD task_assignments.score_snapshot, jsonb).
 * 서비스가 AssignmentScorePolicy의 결과로 만든다. LLM이 낸 숫자는 넣지 않는다(CLAUDE.md 7절).
 */
package com.teamplemate.task.entity;

/**
 * @param score            배분 점수
 * @param ruleVersion      점수를 계산한 규칙 버전
 * @param skillMatch       요구 스킬 중 일치한 개수
 * @param availableMinutes 시험 주간을 반영한 가용 시간(분)
 * @param assignedMinutes  당시 맡고 있던 업무량(분)
 * @throws IllegalArgumentException ruleVersion이 없을 때
 */
public record ScoreSnapshot(
        double score, String ruleVersion, int skillMatch, int availableMinutes, int assignedMinutes) {

    public ScoreSnapshot {
        // 어떤 규칙으로 계산했는지 모르는 점수는 남기지 않는다(ERD 4절 "코드 규칙 버전을 명시")
        if (ruleVersion == null || ruleVersion.isBlank()) {
            throw new IllegalArgumentException("점수 규칙 버전이 필요합니다.");
        }
    }
}
