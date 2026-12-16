/*
 * "다음 상황으로" 버튼의 이동 목표 계산(이슈 #149, PRD F-17). 순수 Java라 DB 없이 단위 테스트한다.
 *
 * 누가 부르나: DemoAdvanceService.next가 DemoNextCandidates(후보 수집)의 결과를 넘겨 부른다.
 * 무엇을 부르나: 아무것도 부르지 않는다(시계도 호출자가 now를 넘긴다).
 *
 * 규칙: now 이후(now와 같은 시각은 제외)의 후보 중 SCHEDULED_CHECK가 아닌 것(투표 마감, 할 일 등 에이전트가 말하거나
 * 결과가 바뀌는 상황)이 하나라도 있으면 그중 가장 이른 것을, 없을 때만 SCHEDULED_CHECK를 고른다(폴백). 정기 점검만으로는
 * 에이전트가 말없이 끝나기 쉬워 하루씩만 늘어나기 때문이다. SCHEDULED_CHECK는 고충 유무와 무관하게 항상 있는 후보라
 * 폴백이어도 응답이 고충 존재에 따라 달라지지 않는다(익명성). 고른 시각은 정각으로 올림한다.
 * 정각으로 올리는 이유: 이동한 정각에 HOURLY 정기 점검 실행을 만들어 에이전트가 새 상황에 반응하게 하려는 것이다
 * (HourlyRunScheduler의 키 규칙이 정각 단위다). 올림은 방 시간대와 무관하게 Instant 기준 시간 단위로 한다.
 * 같은 시각 후보가 겹치면 EventKind 선언 순서(VOTE_CLOSE > TASK_OVERDUE > TASK_DUE_SOON > SCHEDULED_CHECK)로 종류를 정한다.
 */
package com.teamplemate.agentrun.service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;

@Component
public final class DemoNextEventPolicy {

    /**
     * 다음 상황의 종류. 선언 순서가 동시각 우선순위다(앞이 우선).
     * 고충 관련 예정(다음 처리 시각)은 어떤 경우에도 SCHEDULED_CHECK로만 알린다. 방장이 "고충이 있다"는
     * 사실을 알 수 없게 하기 위해서다(익명성).
     */
    public enum EventKind {
        VOTE_CLOSE, TASK_OVERDUE, TASK_DUE_SOON, TASK_RISKY, SCHEDULED_CHECK
    }

    /** 앞으로 올 예정 시각 하나. */
    public record Candidate(Instant at, EventKind kind) {
    }

    /**
     * @param target 이동할 정각
     * @param kind   그 시각을 만든 후보의 종류
     */
    public record Next(Instant target, EventKind kind) {
    }

    /**
     * @param now        방의 현재 시각
     * @param candidates 모든 후보(지난 것이 섞여 있어도 된다)
     * @return 이동 목표. now 이후 후보가 없으면 빈 값(이동하지 않는다)
     */
    public Optional<Next> next(Instant now, List<Candidate> candidates) {
        List<Candidate> future = candidates.stream().filter(candidate -> candidate.at().isAfter(now)).toList();
        // 이른 시각 먼저, 같으면 enum 선언 순서(우선순위)
        Comparator<Candidate> order = Comparator.comparing(Candidate::at).thenComparing(Candidate::kind);
        return future.stream()
                .filter(candidate -> candidate.kind() != EventKind.SCHEDULED_CHECK)
                .min(order)
                .or(() -> future.stream().min(order))
                .map(candidate -> new Next(ceilToHour(candidate.at()), candidate.kind()));
    }

    // 정각이면 그대로, 아니면 다음 정각. 후보가 now 이후이므로 결과도 항상 now보다 뒤다
    private static Instant ceilToHour(Instant at) {
        Instant floor = at.truncatedTo(ChronoUnit.HOURS);
        return floor.equals(at) ? at : floor.plus(1, ChronoUnit.HOURS);
    }
}
