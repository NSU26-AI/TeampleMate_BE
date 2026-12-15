/*
 * 기여 집계 정책(순수 Java, 스프링·DB·LLM 의존 없음). PRD F-16.
 *
 * 업무 이력(task_events)과 출석 사실만으로 팀원별 "기록"을 센다. 발언량, 점수, 순위, 비교는 만들지 않는다.
 * 이력을 (occurredAt, id) 순으로 한 번 훑으며 업무별 상태(현재 담당자, 현재 마감, 완료 여부와
 * 완료 시점의 담당자·마감)를 쌓고, 훑기가 끝난 뒤 팀원별 목록으로 나눈다.
 *
 * 판정 규칙
 *  - 업무의 첫 ASSIGNED 수신자는 "처음 배정", 이후 HANDED_OVER 수신자는 "넘겨받음",
 *    payload.previousAssigneeMemberId는 "넘김"이다.
 *  - 완료는 COMPLETED 행위자가 아니라 그 시점의 담당자 몫이다. 기한은 그 시점의 마감(DUE_CHANGED 반영)과
 *    비교하고 완료 시각이 마감과 같으면 기한 내다.
 *  - COMPLETED 뒤 REOPENED가 오면 완료가 아니다. 다시 완료하면 마지막 완료 기준이다.
 *  - 기간은 방 timezone의 날짜로 from~to 양끝 포함이다. 담당·마감 상태는 기간 전 이력까지 쌓고,
 *    항목으로 세는 것은 이벤트가 기간 안일 때만이다(기간 끝 뒤 이벤트는 아예 읽지 않는다).
 *  - 근거는 항목을 만든 이벤트 ID(오름차순, 중복 없음)다. 무효가 된 완료와 체크리스트 이력은 넣지 않는다.
 */
package com.teamplemate.report.service;

import com.teamplemate.report.port.AttendanceFact;
import com.teamplemate.task.service.TaskEventFact;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

public class ContributionAggregator {

    /** 업무 하나를 훑는 동안 쌓는 상태. */
    private static final class TaskState {
        Long assignee;          // 현재 담당자
        Instant dueAt;          // 현재 마감
        boolean assignedBefore; // 첫 ASSIGNED를 이미 봤는지
        // 최종 유효한 완료(없으면 null): 완료한 때의 담당자·마감·시각·이벤트 id
        Long completedOwner;
        Instant completedDueAt;
        Instant completedAt;
        long completedEventId;
        boolean completedInPeriod;
    }

    /** 팀원 한 명의 목록을 모으는 가변 버퍼. 마지막에 정렬된 불변 목록으로 바꾼다. */
    private static final class Bucket {
        final Set<Long> initial = new TreeSet<>();
        final Set<Long> received = new TreeSet<>();
        final Set<Long> onTime = new TreeSet<>();
        final Set<Long> late = new TreeSet<>();
        final Set<Long> handedOver = new TreeSet<>();
        final Set<Long> evidence = new TreeSet<>();
    }

    public List<MemberRecord> aggregate(List<TaskEventFact> events, List<AttendanceFact> attendance,
            List<Long> memberIds, LocalDate from, LocalDate to, ZoneId zone) {
        Map<Long, Bucket> buckets = new LinkedHashMap<>();
        for (Long memberId : memberIds) {
            buckets.put(memberId, new Bucket()); // 탈퇴했거나 이력이 없어도 빈 기록이 나오게 먼저 만든다
        }

        // 담당·마감 상태는 기간 전 이력까지 쌓아야 하므로 기간 시작 전 이벤트도 훑는다.
        // 기간 끝 날짜 뒤의 이벤트는 "기간 말 시점의 상태"에 영향을 주면 안 되므로 훑지 않는다.
        // 항목으로 세는 것은 이벤트 자체가 기간 안일 때만이다(아래 inPeriod).
        List<TaskEventFact> ordered = events.stream()
                .filter(e -> !e.occurredAt().atZone(zone).toLocalDate().isAfter(to))
                .sorted(Comparator.comparing(TaskEventFact::occurredAt).thenComparingLong(TaskEventFact::id))
                .toList();

        Map<Long, TaskState> states = new HashMap<>();
        for (TaskEventFact e : ordered) {
            TaskState s = states.computeIfAbsent(e.taskId(), k -> new TaskState());
            boolean inPeriod = !e.occurredAt().atZone(zone).toLocalDate().isBefore(from);
            switch (e.kind()) {
                case ASSIGNED -> {
                    Long assignee = number(e.payload().get("assigneeMemberId"));
                    s.assignee = assignee;
                    s.dueAt = instant(e.payload().get("dueAt"), s.dueAt);
                    if (inPeriod && !s.assignedBefore && assignee != null) {
                        bucket(buckets, assignee).initial.add(e.taskId());
                        bucket(buckets, assignee).evidence.add(e.id());
                    }
                    s.assignedBefore = true;
                }
                case HANDED_OVER -> {
                    Long receiver = number(e.payload().get("assigneeMemberId"));
                    Long previous = number(e.payload().get("previousAssigneeMemberId"));
                    s.assignee = receiver;
                    s.dueAt = instant(e.payload().get("dueAt"), s.dueAt);
                    if (inPeriod && receiver != null) {
                        bucket(buckets, receiver).received.add(e.taskId());
                        bucket(buckets, receiver).evidence.add(e.id());
                    }
                    if (inPeriod && previous != null) {
                        bucket(buckets, previous).handedOver.add(e.taskId());
                        bucket(buckets, previous).evidence.add(e.id());
                    }
                }
                case DUE_CHANGED -> s.dueAt = instant(e.payload().get("after"), s.dueAt);
                case COMPLETED -> {
                    s.completedOwner = s.assignee; // 행위자가 아니라 당시 담당자 몫
                    s.completedDueAt = s.dueAt;
                    s.completedAt = e.occurredAt();
                    s.completedEventId = e.id();
                    s.completedInPeriod = inPeriod; // 기간 전 완료는 세지 않는다
                }
                case REOPENED -> s.completedOwner = null; // 완료 무효
                default -> { } // 체크리스트 등 기여 항목을 만들지 않는 이력은 무시한다
            }
        }

        // 훑기가 끝난 뒤 최종 유효한 완료만 기한 내/늦음으로 나눈다
        states.forEach((taskId, s) -> {
            if (s.completedOwner == null || !s.completedInPeriod) {
                return;
            }
            Bucket b = bucket(buckets, s.completedOwner);
            boolean late = s.completedDueAt != null && s.completedAt.isAfter(s.completedDueAt);
            (late ? b.late : b.onTime).add(taskId);
            b.evidence.add(s.completedEventId);
        });

        // 출석: 기록이 있는 회의만 전체, arrived인 것만 참석
        Map<Long, Set<Long>> invited = new HashMap<>();
        Map<Long, Set<Long>> arrived = new HashMap<>();
        for (AttendanceFact a : attendance) {
            invited.computeIfAbsent(a.memberId(), k -> new HashSet<>()).add(a.meetingId());
            if (a.arrived()) {
                arrived.computeIfAbsent(a.memberId(), k -> new HashSet<>()).add(a.meetingId());
            }
        }

        List<MemberRecord> result = new ArrayList<>();
        buckets.forEach((memberId, b) -> result.add(new MemberRecord(memberId,
                List.copyOf(b.initial), List.copyOf(b.received), List.copyOf(b.onTime), List.copyOf(b.late),
                List.copyOf(b.handedOver),
                arrived.getOrDefault(memberId, Set.of()).size(),
                invited.getOrDefault(memberId, Set.of()).size(),
                List.copyOf(b.evidence))));
        return result;
    }

    /** 입력 memberIds에 없는 사람(예: 기간 밖 이력의 다른 방 사람)이 나오면 결과에는 안 나오게 버퍼만 임시로 둔다. */
    private static Bucket bucket(Map<Long, Bucket> buckets, long memberId) {
        Bucket b = buckets.get(memberId);
        return b != null ? b : new Bucket(); // 대상 밖 팀원은 버려지는 버퍼에 쓴다
    }

    /** payload 숫자는 JSON 복원 과정에서 Integer/Long이 섞이므로 Number로 읽는다. */
    private static Long number(Object value) {
        return value instanceof Number n ? n.longValue() : null;
    }

    /**
     * payload의 ISO 8601 문자열(Z, +09:00 모두)을 읽는다. 값이 없거나 문자열이 아니면 기존 값(fallback)을 유지한다.
     * 문자열인데 형식이 틀리면 조용히 넘기지 않고 DateTimeParseException을 그대로 던진다(깨진 이력으로 집계하지 않으려는 것).
     */
    private static Instant instant(Object value, Instant fallback) {
        return value instanceof String text ? OffsetDateTime.parse(text).toInstant() : fallback;
    }
}
