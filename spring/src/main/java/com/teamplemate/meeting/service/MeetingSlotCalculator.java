package com.teamplemate.meeting.service;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** 회의 참석자의 바쁜 시간을 기준으로 30분 간격의 후보를 계산한다. */
public final class MeetingSlotCalculator {
    private static final Duration SLOT = Duration.ofMinutes(30);
    private static final int MAX_CANDIDATES = 3;

    private MeetingSlotCalculator() { }

    public record Search(Instant from, Instant to, int durationMinutes, LocalTime dayStart, LocalTime dayEnd,
            boolean includeWeekends) { }
    public record Busy(long memberId, Instant startsAt, Instant endsAt) { }
    public record Candidate(Instant startsAt, Instant endsAt, String relaxation, Long lateMemberId, Instant lateJoinAt) { }

    /** 단축을 적용하기 전에 NONE과 LATE_JOIN을 각각 전체 범위에서 확인한다. */
    public static List<Candidate> fullDuration(Search search, ZoneId zone, Set<Long> members, List<Busy> busy) {
        if (members.isEmpty() || !search.from().isBefore(search.to()) || search.durationMinutes() < 30
                || search.durationMinutes() % 30 != 0 || !search.dayStart().isBefore(search.dayEnd())) {
            throw new IllegalArgumentException("후보 검색 범위가 올바르지 않습니다.");
        }
        if (Duration.between(search.from(), search.to()).toMinutes() < search.durationMinutes()) return List.of();
        var none = collect(starts(search, zone), search.durationMinutes(), members, busy, false, zone);
        if (!none.isEmpty()) return none;
        return collect(starts(search, zone), search.durationMinutes(), members, busy, true, zone);
    }

    /** 원래 길이의 후보가 없을 때만 30분씩 줄여 전원이 참석할 수 있는 후보를 찾는다. */
    public static List<Candidate> search(Search search, ZoneId zone, Set<Long> members, List<Busy> busy) {
        var full = fullDuration(search, zone, members, busy);
        if (!full.isEmpty()) return full;
        long windowMinutes = Duration.between(search.from(), search.to()).toMinutes();
        int longest = (int) Math.min((long) search.durationMinutes() - 30, (windowMinutes / 30) * 30);
        for (int minutes = longest; minutes >= 30; minutes -= 30) {
            var shorter = new Search(search.from(), search.to(), minutes, search.dayStart(), search.dayEnd(),
                    search.includeWeekends());
            var candidates = collect(starts(shorter, zone), minutes, members, busy, false, zone);
            if (!candidates.isEmpty()) {
                return candidates.stream().map(c -> new Candidate(c.startsAt(), c.endsAt(), "SHORTEN", null, null)).toList();
            }
        }
        return List.of();
    }

    private static Stream<Instant> starts(Search search, ZoneId zone) {
        LocalDate first = search.from().atZone(zone).toLocalDate();
        LocalDate last = search.to().atZone(zone).toLocalDate();
        Duration duration = Duration.ofMinutes(search.durationMinutes());
        return Stream.iterate(first, date -> !date.isAfter(last), date -> date.plusDays(1))
                .filter(date -> search.includeWeekends() || (date.getDayOfWeek() != DayOfWeek.SATURDAY
                        && date.getDayOfWeek() != DayOfWeek.SUNDAY))
                .flatMap(date -> {
                    Instant windowStart = date.atTime(search.dayStart()).atZone(zone).toInstant();
                    Instant windowEnd = date.atTime(search.dayEnd()).atZone(zone).toInstant();
                    Instant earliest = windowStart.isAfter(search.from()) ? windowStart : search.from();
                    var local = earliest.atZone(zone).withSecond(0).withNano(0);
                    if (local.toInstant().isBefore(earliest)) local = local.plusMinutes(1);
                    int remainder = local.getMinute() % 30;
                    if (remainder != 0) local = local.plusMinutes(30 - remainder);
                    return Stream.iterate(local.toInstant(), at -> !at.plus(duration).isAfter(windowEnd)
                            && !at.plus(duration).isAfter(search.to()), at -> at.plus(SLOT));
                });
    }

    private static List<Candidate> collect(Stream<Instant> starts, int minutes, Set<Long> members, List<Busy> busy,
            boolean late, ZoneId zone) {
        var feasible = new ArrayList<Candidate>();
        Duration duration = Duration.ofMinutes(minutes);
        var iterator = starts.iterator();
        while (iterator.hasNext()) {
            Instant start = iterator.next();
            Instant end = start.plus(duration);
            Instant join = start.plus(SLOT);
            if (late && !join.isBefore(end)) continue;
            Long lateMember = null;
            boolean valid = true;
            for (long member : members) {
                boolean any = overlaps(busy, member, start, end);
                if (!any) continue;
                if (!late || lateMember != null || overlaps(busy, member, join, end)) {
                    valid = false;
                    break;
                }
                lateMember = member;
            }
            if (valid && (!late || lateMember != null)) {
                feasible.add(new Candidate(start, end, late ? "LATE_JOIN" : "NONE", lateMember,
                        late ? join : null));
            }
        }
        return diversify(feasible, zone);
    }

    private static List<Candidate> diversify(List<Candidate> feasible, ZoneId zone) {
        if (feasible.size() <= MAX_CANDIDATES) return List.copyOf(feasible);

        Map<LocalDate, Candidate> earliestByDate = feasible.stream().collect(Collectors.toMap(
                candidate -> candidate.startsAt().atZone(zone).toLocalDate(),
                candidate -> candidate, (earlier, ignored) -> earlier, LinkedHashMap::new));
        var selected = new ArrayList<Candidate>();
        earliestByDate.values().stream().limit(MAX_CANDIDATES).forEach(selected::add);
        for (Candidate candidate : feasible) {
            if (selected.size() == MAX_CANDIDATES) break;
            if (selected.stream().noneMatch(chosen -> overlaps(candidate, chosen))) selected.add(candidate);
        }
        return selected.stream().sorted(Comparator.comparing(Candidate::startsAt)).toList();
    }

    private static boolean overlaps(Candidate left, Candidate right) {
        return left.startsAt().isBefore(right.endsAt()) && right.startsAt().isBefore(left.endsAt());
    }

    private static boolean overlaps(List<Busy> busy, long member, Instant start, Instant end) {
        return busy.stream().anyMatch(b -> b.memberId() == member && b.startsAt().isBefore(end)
                && b.endsAt().isAfter(start));
    }
}
