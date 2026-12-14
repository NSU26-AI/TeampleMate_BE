/*
 * 기여 집계 정책 단위 테스트(F-16). 스프링 컨텍스트와 DB 없이 이력 목록만으로 검증한다.
 * 이력 id는 테스트 안에서 직접 정해 "근거 이벤트 ID"를 눈으로 확인할 수 있게 한다.
 */
package com.teamplemate.report.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.report.port.AttendanceFact;
import com.teamplemate.task.entity.TaskEventKind;
import com.teamplemate.task.service.TaskEventFact;
import java.lang.reflect.RecordComponent;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ContributionAggregatorTest {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final LocalDate FROM = LocalDate.of(2026, 12, 1);
    private static final LocalDate TO = LocalDate.of(2026, 12, 14);
    private static final long TASK = 100L;
    private static final long A = 1L;
    private static final long B = 2L;

    private final ContributionAggregator aggregator = new ContributionAggregator();

    /** 기간 안의 UTC 시각. 12월 {day}일 {hour}시(UTC). */
    private static Instant at(int day, int hour) {
        return Instant.parse(String.format("2026-12-%02dT%02d:00:00Z", day, hour));
    }

    /** 최초 배정 이력. 서비스의 accept()와 같은 payload 모양(previousAssigneeMemberId는 null). */
    private static TaskEventFact assigned(long id, long taskId, long assignee, Instant dueAt, Instant at) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("previousAssigneeMemberId", null);
        payload.put("assigneeMemberId", assignee);
        payload.put("dueAt", dueAt.toString());
        return new TaskEventFact(id, taskId, assignee, TaskEventKind.ASSIGNED, payload, at);
    }

    /** 재배분 이력. actor는 넘겨받은 사람, payload에 넘긴 사람이 들어간다. JSON 복원 시 Integer가 섞이는 상황을 흉내 낸다. */
    private static TaskEventFact handedOver(long id, long taskId, long previous, long receiver, Instant dueAt,
            Instant at) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("previousAssigneeMemberId", (int) previous);
        payload.put("assigneeMemberId", (int) receiver);
        payload.put("dueAt", dueAt.toString());
        return new TaskEventFact(id, taskId, receiver, TaskEventKind.HANDED_OVER, payload, at);
    }

    private static TaskEventFact completed(long id, long taskId, long actor, Instant at) {
        return new TaskEventFact(id, taskId, actor, TaskEventKind.COMPLETED,
                Map.of("before", "IN_PROGRESS", "after", "DONE"), at);
    }

    private static TaskEventFact reopened(long id, long taskId, long actor, Instant at) {
        return new TaskEventFact(id, taskId, actor, TaskEventKind.REOPENED,
                Map.of("before", "DONE", "after", "IN_PROGRESS"), at);
    }

    private static TaskEventFact dueChanged(long id, long taskId, long actor, Instant before, Instant after,
            Instant at) {
        return new TaskEventFact(id, taskId, actor, TaskEventKind.DUE_CHANGED,
                Map.of("before", before.toString(), "after", after.toString()), at);
    }

    private MemberRecord of(List<MemberRecord> result, long memberId) {
        return result.stream().filter(r -> r.memberId() == memberId).findFirst().orElseThrow();
    }

    private List<MemberRecord> run(List<TaskEventFact> events, List<AttendanceFact> attendance, List<Long> members) {
        return aggregator.aggregate(events, attendance, members, FROM, TO, SEOUL);
    }

    @Test
    @DisplayName("첫 ASSIGNED 수신자는 처음 배정, 이후 HANDED_OVER 수신자는 넘겨받음, 넘긴 사람은 넘긴 할 일에 들어간다")
    void firstAssignedIsInitial() {
        List<TaskEventFact> events = List.of(
                assigned(1, TASK, A, at(10, 0), at(2, 1)),
                handedOver(2, TASK, A, B, at(10, 0), at(3, 1)));

        List<MemberRecord> result = run(events, List.of(), List.of(A, B));

        assertThat(of(result, A).initialTaskIds()).containsExactly(TASK);
        assertThat(of(result, A).handedOverTaskIds()).containsExactly(TASK);
        assertThat(of(result, A).receivedTaskIds()).isEmpty();
        assertThat(of(result, B).receivedTaskIds()).containsExactly(TASK);
        assertThat(of(result, B).initialTaskIds()).isEmpty();
        assertThat(of(result, B).handedOverTaskIds()).isEmpty();
    }

    @Test
    @DisplayName("기한은 그 시점의 마감으로 비교한다: DUE_CHANGED로 늘어난 마감을 쓰고, 완료 시각이 마감과 같으면 기한 내다")
    void completedOnTimeUsesDueAtThatTime() {
        // 처음 마감은 5일 0시인데 4일에 10일 0시로 미뤘다. 6일 완료는 늦은 것이 아니다
        List<TaskEventFact> events = List.of(
                assigned(1, TASK, A, at(5, 0), at(2, 1)),
                dueChanged(2, TASK, A, at(5, 0), at(10, 0), at(4, 1)),
                completed(3, TASK, A, at(6, 1)),
                // 두 번째 업무: 완료 시각이 마감과 정확히 같다(경계 포함 = 기한 내)
                assigned(4, 200L, A, at(8, 3), at(2, 2)),
                completed(5, 200L, A, at(8, 3)),
                // 세 번째 업무: 마감보다 1시간 늦다
                assigned(6, 300L, A, at(8, 3), at(2, 3)),
                completed(7, 300L, A, at(8, 4)));

        MemberRecord a = of(run(events, List.of(), List.of(A)), A);

        assertThat(a.completedOnTimeTaskIds()).containsExactly(TASK, 200L);
        assertThat(a.completedLateTaskIds()).containsExactly(300L);
    }

    @Test
    @DisplayName("완료 뒤에 REOPENED가 오면 완료 목록에 없고, 다시 완료하면 마지막 완료 기준으로 센다")
    void reopenedAfterCompletionIsNotCompleted() {
        List<TaskEventFact> events = List.of(
                assigned(1, TASK, A, at(10, 0), at(2, 1)),
                completed(2, TASK, A, at(3, 1)),
                reopened(3, TASK, A, at(4, 1)),
                // 다른 업무: 한 번 열렸다가 다시 완료된 경우
                assigned(4, 200L, A, at(10, 0), at(2, 2)),
                completed(5, 200L, A, at(3, 2)),
                reopened(6, 200L, A, at(4, 2)),
                completed(7, 200L, A, at(5, 2)));

        MemberRecord a = of(run(events, List.of(), List.of(A)), A);

        assertThat(a.completedOnTimeTaskIds()).containsExactly(200L);
        assertThat(a.completedLateTaskIds()).isEmpty();
        // 끝까지 열려 있는 업무의 완료 이력은 근거에도 남지 않는다
        assertThat(a.evidenceEventIds()).doesNotContain(2L);
    }

    @Test
    @DisplayName("완료는 그 시점의 담당자 몫이다: 넘겨받기 전 완료는 이전 담당자, 넘겨받은 뒤 완료는 새 담당자")
    void completionBelongsToAssigneeAtThatTime() {
        // A가 완료했다가 재오픈되어 B에게 넘어갔고, B가 다시 완료한 경우와 함께 본다
        List<TaskEventFact> events = List.of(
                assigned(1, TASK, A, at(10, 0), at(2, 1)),
                completed(2, TASK, A, at(3, 1)),
                // 다른 업무: 완료가 넘겨받기보다 먼저 일어났고 재오픈되지 않았다(실제 서비스는 막지만 몫 판정만 본다)
                assigned(3, 200L, A, at(10, 0), at(2, 2)),
                completed(4, 200L, B, at(3, 2)),
                handedOver(5, 200L, A, B, at(10, 0), at(4, 2)),
                // 세 번째 업무: 넘겨받은 뒤 새 담당자가 완료
                assigned(6, 300L, A, at(10, 0), at(2, 3)),
                handedOver(7, 300L, A, B, at(10, 0), at(3, 3)),
                completed(8, 300L, B, at(5, 3)));

        List<MemberRecord> result = run(events, List.of(), List.of(A, B));

        // 완료 이벤트의 행위자가 아니라 당시 담당자가 기준이다
        assertThat(of(result, A).completedOnTimeTaskIds()).containsExactly(TASK, 200L);
        assertThat(of(result, B).completedOnTimeTaskIds()).containsExactly(300L);
    }

    @Test
    @DisplayName("기간 필터는 방 timezone 날짜로 한다: 양 끝 날짜는 포함하고 그 밖의 이벤트는 제외한다")
    void periodFilterUsesRoomZone() {
        // UTC 11-30 15:00 = 서울 12-01 00:00 (시작일 포함), UTC 12-14 14:59 = 서울 12-14 23:59 (끝일 포함)
        // UTC 11-30 14:59 = 서울 11-30 23:59 (제외), UTC 12-14 15:00 = 서울 12-15 00:00 (제외)
        List<TaskEventFact> events = List.of(
                assigned(1, 101L, A, at(20, 0), Instant.parse("2026-11-30T15:00:00Z")),
                assigned(2, 102L, A, at(20, 0), Instant.parse("2026-12-14T14:59:00Z")),
                assigned(3, 103L, A, at(20, 0), Instant.parse("2026-11-30T14:59:00Z")),
                assigned(4, 104L, A, at(20, 0), Instant.parse("2026-12-14T15:00:00Z")));

        MemberRecord a = of(run(events, List.of(), List.of(A)), A);

        assertThat(a.initialTaskIds()).containsExactly(101L, 102L);
        assertThat(a.evidenceEventIds()).containsExactly(1L, 2L);
    }

    @Test
    @DisplayName("기간 전에 배정된 업무를 기간 안에 완료하면 완료가 그 담당자 몫으로 집계된다(처음 배정은 세지 않는다)")
    void completedInPeriodCountsEvenIfAssignedBefore() {
        List<TaskEventFact> events = List.of(
                assigned(1, TASK, A, at(20, 0), Instant.parse("2026-11-20T01:00:00Z")),
                completed(2, TASK, A, at(3, 1)));

        MemberRecord a = of(run(events, List.of(), List.of(A)), A);

        assertThat(a.completedOnTimeTaskIds()).containsExactly(TASK);
        assertThat(a.initialTaskIds()).isEmpty();
        assertThat(a.evidenceEventIds()).containsExactly(2L);
    }

    @Test
    @DisplayName("기간 끝 날짜 뒤의 이벤트는 읽지 않는다: 기간 안 완료 뒤의 기간 밖 REOPENED, 기간 밖 HANDED_OVER는 무시한다")
    void eventsAfterPeriodEndAreIgnored() {
        List<TaskEventFact> events = List.of(
                assigned(1, TASK, A, at(20, 0), at(2, 1)),
                completed(2, TASK, A, at(5, 1)),
                // 기간(12-14) 뒤: 재오픈과 다른 사람에게 넘김. 기간 말 상태에는 영향이 없어야 한다
                reopened(3, TASK, A, at(20, 1)),
                handedOver(4, TASK, A, B, at(25, 0), at(21, 1)));

        List<MemberRecord> result = run(events, List.of(), List.of(A, B));

        assertThat(of(result, A).completedOnTimeTaskIds()).containsExactly(TASK);
        assertThat(of(result, A).handedOverTaskIds()).isEmpty();
        assertThat(of(result, B).receivedTaskIds()).isEmpty();
        assertThat(of(result, A).evidenceEventIds()).containsExactly(1L, 2L);
    }

    @Test
    @DisplayName("기간 전에 완료된 업무(재오픈 없음)는 완료로 세지 않는다")
    void completionBeforePeriodIsNotCounted() {
        List<TaskEventFact> events = List.of(
                assigned(1, TASK, A, at(20, 0), Instant.parse("2026-11-20T01:00:00Z")),
                completed(2, TASK, A, Instant.parse("2026-11-25T01:00:00Z")));

        MemberRecord a = of(run(events, List.of(), List.of(A)), A);

        assertThat(a.completedOnTimeTaskIds()).isEmpty();
        assertThat(a.completedLateTaskIds()).isEmpty();
        assertThat(a.initialTaskIds()).isEmpty();
        assertThat(a.evidenceEventIds()).isEmpty();
    }

    @Test
    @DisplayName("A에서 B로 넘겼다가 다시 A로 돌아오면 A는 처음 배정·넘겨받음·넘김 모두에 들어가고 B는 넘겨받음·넘김에 들어간다")
    void handedOverAndBackToOriginalAssignee() {
        List<TaskEventFact> events = List.of(
                assigned(1, TASK, A, at(20, 0), at(2, 1)),
                handedOver(2, TASK, A, B, at(20, 0), at(3, 1)),
                handedOver(3, TASK, B, A, at(20, 0), at(4, 1)),
                completed(4, TASK, A, at(6, 1)));

        List<MemberRecord> result = run(events, List.of(), List.of(A, B));

        assertThat(of(result, A).initialTaskIds()).containsExactly(TASK);
        assertThat(of(result, A).receivedTaskIds()).containsExactly(TASK);
        assertThat(of(result, A).handedOverTaskIds()).containsExactly(TASK);
        assertThat(of(result, A).completedOnTimeTaskIds()).containsExactly(TASK);
        assertThat(of(result, B).receivedTaskIds()).containsExactly(TASK);
        assertThat(of(result, B).handedOverTaskIds()).containsExactly(TASK);
        assertThat(of(result, B).completedOnTimeTaskIds()).isEmpty();
    }

    @Test
    @DisplayName("기간 전 ASSIGNED 뒤 기간 안 HANDED_OVER면 넘긴 사람이 넘김에 들어가고, HANDED_OVER의 마감이 완료 판정 마감이 된다")
    void handedOverInPeriodAfterAssignedBeforePeriod() {
        // 처음 마감은 20일이지만 인계 때 4일 0시로 바뀌었다. 5일 0시 완료는 새 마감보다 늦다
        List<TaskEventFact> events = List.of(
                assigned(1, TASK, A, at(20, 0), Instant.parse("2026-11-20T01:00:00Z")),
                handedOver(2, TASK, A, B, at(4, 0), at(3, 1)),
                completed(3, TASK, B, at(5, 0)));

        List<MemberRecord> result = run(events, List.of(), List.of(A, B));

        assertThat(of(result, A).initialTaskIds()).isEmpty();
        assertThat(of(result, A).handedOverTaskIds()).containsExactly(TASK);
        assertThat(of(result, B).receivedTaskIds()).containsExactly(TASK);
        assertThat(of(result, B).completedLateTaskIds()).containsExactly(TASK);
        assertThat(of(result, B).completedOnTimeTaskIds()).isEmpty();
    }

    @Test
    @DisplayName("마감 문자열이 +09:00 offset이어도 읽는다")
    void offsetDueAtIsParsed() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("previousAssigneeMemberId", null);
        payload.put("assigneeMemberId", A);
        payload.put("dueAt", "2026-12-05T09:00:00+09:00"); // = 12-05 00:00Z
        List<TaskEventFact> events = List.of(
                new TaskEventFact(1, TASK, A, TaskEventKind.ASSIGNED, payload, at(2, 1)),
                completed(2, TASK, A, at(5, 0)),
                new TaskEventFact(3, 200L, A, TaskEventKind.ASSIGNED, payload, at(2, 2)),
                completed(4, 200L, A, at(5, 1)));

        MemberRecord a = of(run(events, List.of(), List.of(A)), A);

        assertThat(a.completedOnTimeTaskIds()).containsExactly(TASK);
        assertThat(a.completedLateTaskIds()).containsExactly(200L);
    }

    @Test
    @DisplayName("참석은 참석 예정자로 기록된 회의만 전체 횟수에 세고, 실제 도착한 회의만 참석으로 센다")
    void attendanceCountsOnlyInvitedMeetings() {
        // A는 회의 1·2·3 예정 중 1·3 참석, B는 회의 1만 예정이고 불참. 회의 4는 B가 예정자가 아니라 기록 자체가 없다
        List<AttendanceFact> attendance = List.of(
                new AttendanceFact(1, A, true),
                new AttendanceFact(2, A, false),
                new AttendanceFact(3, A, true),
                new AttendanceFact(1, B, false));

        List<MemberRecord> result = run(List.of(), attendance, List.of(A, B));

        assertThat(of(result, A).attendedMeetings()).isEqualTo(2);
        assertThat(of(result, A).totalMeetings()).isEqualTo(3);
        assertThat(of(result, B).attendedMeetings()).isZero();
        assertThat(of(result, B).totalMeetings()).isEqualTo(1);
    }

    @Test
    @DisplayName("탈퇴한 팀원도 입력 memberIds에 있으면 결과에 나오고, 이력이 없으면 빈 기록으로 나온다")
    void leftMemberStillAggregated() {
        long leftMember = 9L;
        List<TaskEventFact> events = List.of(
                assigned(1, TASK, leftMember, at(10, 0), at(2, 1)),
                completed(2, TASK, leftMember, at(3, 1)));

        List<MemberRecord> result = run(events, List.of(), List.of(A, leftMember));

        assertThat(result).extracting(MemberRecord::memberId).containsExactlyInAnyOrder(A, leftMember);
        assertThat(of(result, leftMember).initialTaskIds()).containsExactly(TASK);
        assertThat(of(result, leftMember).completedOnTimeTaskIds()).containsExactly(TASK);
        // 이력이 하나도 없는 팀원도 목록과 횟수가 0으로 채워진 기록이 나온다
        MemberRecord empty = of(result, A);
        assertThat(empty.initialTaskIds()).isEmpty();
        assertThat(empty.evidenceEventIds()).isEmpty();
        assertThat(empty.totalMeetings()).isZero();
    }

    @Test
    @DisplayName("근거는 항목을 만든 이벤트 ID이며 정렬되어 있고 중복이 없다")
    void evidenceIdsAreEventIds() {
        // 입력 순서를 일부러 뒤섞는다. 집계는 (occurredAt, id) 순으로 훑되 결과 근거는 id 오름차순이다
        List<TaskEventFact> events = List.of(
                completed(30, TASK, A, at(4, 1)),
                handedOver(20, TASK, A, B, at(10, 0), at(3, 1)),
                assigned(10, TASK, A, at(10, 0), at(2, 1)),
                // 항목을 만들지 않는 이벤트(체크리스트 체크)는 근거에 들어가지 않는다
                new TaskEventFact(40, TASK, A, TaskEventKind.STEP_CHECKED,
                        Map.of("stepId", "1", "text", "자료 조사"), at(2, 5)));

        List<MemberRecord> result = run(events, List.of(), List.of(A, B));

        // A: 처음 배정(10) + 넘김(20). 30의 완료는 넘긴 뒤라 B 몫이 아니라 담당 B로 간다
        assertThat(of(result, A).evidenceEventIds()).containsExactly(10L, 20L);
        // B: 넘겨받음(20) + 담당자로서의 완료(30)
        assertThat(of(result, B).evidenceEventIds()).containsExactly(20L, 30L);
        assertThat(of(result, A).evidenceEventIds()).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("결과 타입에는 발언량·점수·순위·비교 필드가 끼어들 수 없다: 컴포넌트 이름이 9개로 고정")
    void outputHasNoScoreRankOrComparisonFields() {
        Set<String> names = Arrays.stream(MemberRecord.class.getRecordComponents())
                .map(RecordComponent::getName).collect(Collectors.toSet());

        assertThat(names).containsExactlyInAnyOrder(
                "memberId", "initialTaskIds", "receivedTaskIds", "completedOnTimeTaskIds",
                "completedLateTaskIds", "handedOverTaskIds", "attendedMeetings", "totalMeetings",
                "evidenceEventIds");
    }
}
