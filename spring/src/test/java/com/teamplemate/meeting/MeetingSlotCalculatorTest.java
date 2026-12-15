package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.meeting.service.MeetingSlotCalculator;
import com.teamplemate.meeting.service.MeetingSlotCalculator.Busy;
import com.teamplemate.meeting.service.MeetingSlotCalculator.Search;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MeetingSlotCalculatorTest {
    private final ZoneId zone = ZoneId.of("Asia/Seoul");
    private final Instant start = Instant.parse("2026-12-15T00:00:00Z");

    @Test
    void prefersEveryoneFreeAndLimitsToThree() {
        var candidates = MeetingSlotCalculator.fullDuration(search(210, 60), zone, Set.of(1L, 2L),
                List.of(new Busy(1, start, start.plusSeconds(1800))));
        assertThat(candidates).hasSize(3);
        assertThat(candidates).allMatch(c -> c.relaxation().equals("NONE"));
        assertThat(candidates.getFirst().startsAt()).isEqualTo(start.plusSeconds(1800));
        assertThat(candidates.getFirst().lateMemberId()).isNull();
        assertThat(candidates.get(1).startsAt()).isEqualTo(candidates.getFirst().endsAt());
    }

    @Test
    void allowsExactlyOneMemberToJoinAfterThirtyMinutes() {
        var search = search(60, 60);
        var one = MeetingSlotCalculator.fullDuration(search, zone, Set.of(1L, 2L),
                List.of(new Busy(1, start, start.plusSeconds(1800))));
        assertThat(one).hasSize(1);
        assertThat(one.getFirst().relaxation()).isEqualTo("LATE_JOIN");
        assertThat(one.getFirst().lateMemberId()).isEqualTo(1L);
        assertThat(one.getFirst().lateJoinAt()).isEqualTo(start.plusSeconds(1800));
        assertThat(MeetingSlotCalculator.fullDuration(search, zone, Set.of(1L, 2L),
                List.of(new Busy(1, start, start.plusSeconds(1800)),
                        new Busy(2, start, start.plusSeconds(1800))))).isEmpty();
    }

    @Test
    void shortensInThirtyMinuteStepsOnlyAfterFullAndLateFail() {
        var busy = List.of(new Busy(1, start.plusSeconds(3600), start.plusSeconds(5400)));
        var result = MeetingSlotCalculator.search(search(90, 90), zone, Set.of(1L, 2L), busy);
        assertThat(result).hasSize(1);
        assertThat(result.getFirst().relaxation()).isEqualTo("SHORTEN");
        assertThat(result.getFirst().endsAt()).isEqualTo(start.plusSeconds(3600));
        assertThat(MeetingSlotCalculator.search(search(30, 30), zone, Set.of(1L),
                List.of(new Busy(1, start, start.plusSeconds(1800))))).isEmpty();
    }

    @Test
    void respectsLocalWindowsAndWeekendExclusion() {
        var saturday = Instant.parse("2026-12-19T00:00:00Z");
        var search = new Search(saturday, saturday.plusSeconds(86400), 30, LocalTime.of(9, 0),
                LocalTime.of(10, 0), false);
        assertThat(MeetingSlotCalculator.fullDuration(search, zone, Set.of(1L), List.of())).isEmpty();
        var weekends = new Search(search.from(), search.to(), 30, search.dayStart(), search.dayEnd(), true);
        assertThat(MeetingSlotCalculator.fullDuration(weekends, zone, Set.of(1L), List.of())).hasSize(2);
    }

    @Test
    void choosesEarliestCandidateFromDifferentDaysBeforeRepeatingADay() {
        var search = new Search(start, start.plusSeconds(3 * 86400L), 60, LocalTime.of(9, 0),
                LocalTime.of(12, 0), true);

        var candidates = MeetingSlotCalculator.fullDuration(search, zone, Set.of(1L), List.of());

        assertThat(candidates).hasSize(3);
        assertThat(candidates).extracting(c -> c.startsAt().atZone(zone).toLocalDate()).doesNotHaveDuplicates();
        assertThat(candidates).allMatch(c -> c.startsAt().atZone(zone).toLocalTime().equals(LocalTime.of(9, 0)));
    }

    @Test
    void fillsRemainingCandidatesWithNonOverlappingTimesWhenOnlyOneDayIsAvailable() {
        var search = new Search(start, start.plusSeconds(3 * 3600L), 60, LocalTime.of(9, 0),
                LocalTime.of(12, 0), true);

        var candidates = MeetingSlotCalculator.fullDuration(search, zone, Set.of(1L), List.of());

        assertThat(candidates).hasSize(3);
        assertThat(candidates.get(1).startsAt()).isEqualTo(candidates.get(0).endsAt());
        assertThat(candidates.get(2).startsAt()).isEqualTo(candidates.get(1).endsAt());
    }

    private Search search(int windowMinutes, int duration) {
        return new Search(start, start.plusSeconds(windowMinutes * 60L), duration, LocalTime.of(9, 0),
                LocalTime.of(9, 0).plusMinutes(windowMinutes), true);
    }
}
