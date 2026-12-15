/*
 * 담당 후보 어댑터(RoomAssigneeCandidateAdapter)의 실제 동작을 고정한다(이슈 #109).
 *
 * 기준: AssigneeCandidatePort 계약("ACTIVE 멤버의 프로필만"), AvailabilityPolicy(방 시간대 09:00~22:00에서 바쁜 구간 제외),
 *       PRD "배분 점수는 Spring이 계산" (가용 시간은 시간표 데이터에서 코드가 구한다).
 * 막으려는 잘못: 나간 팀원·탈퇴 사용자가 후보에 남는 것, 다른 방 사람이 섞이는 것, 초안(DRAFT) 시간표가 바쁨으로 세어지는 것,
 *               UTC 기준으로 하루를 세는 것, 시간표가 없는 팀원 때문에 예외가 나는 것, 후보 순서가 흔들려 같은 시나리오가
 *               다른 결과를 내는 것.
 * 어댑터는 BFakePortConfig의 @Primary Fake와 별개로 구체 클래스로 주입받는다. 방 시각·시간대는 FakeRoomClockPort로 고정한다.
 */
package com.teamplemate.task;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.task.port.AssigneeCandidatePort;
import com.teamplemate.task.port.AssigneeCandidatePort.AssigneeProfile;
import com.teamplemate.task.port.RoomAssigneeCandidateAdapter;
import com.teamplemate.vote.VoteRows;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class RoomAssigneeCandidateAdapterTest {

    // 2026-12-14는 월요일이다(schedule_events.day_of_week 1 = 월). 09:00 KST = 00:00Z
    private static final Instant MON_0900_KST = Instant.parse("2026-12-14T00:00:00Z");
    private static final Instant MON_2200_KST = Instant.parse("2026-12-14T13:00:00Z");
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    // 하루 가용 창(09:00~22:00)의 길이
    private static final int FULL_DAY = 780;

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private RoomAssigneeCandidateAdapter adapter;
    @Autowired
    private FakeRoomClockPort clock;
    @Autowired
    private ApplicationContext context;

    private long room;

    @BeforeEach
    void seed() {
        VoteRows.clear(jdbc);
        clock.clear();
        room = VoteRows.room(jdbc);
        clock.setRoomNow(room, MON_0900_KST);
        clock.setRoomZone(room, SEOUL);
    }

    @Test
    @DisplayName("수업이 있는 팀원은 없는 팀원보다 가용 분이 작다. 확정 시간표가 없는 팀원은 예외 없이 하루 창이 꽉 찬다")
    void classReducesAvailability() {
        long busy = VoteRows.member(jdbc, room, "바쁜팀원", "ACTIVE");
        long free = VoteRows.member(jdbc, room, "한가한팀원", "ACTIVE");
        long timetable = timetable(userOf(busy), "CONFIRMED", 1);
        weeklyClass(userOf(busy), timetable, 1, "10:00", "12:00");

        Map<Long, AssigneeProfile> profiles = byMember(adapter.findActiveProfiles(room, MON_2200_KST));

        assertThat(profiles.get(busy).availableMinutes()).isEqualTo(FULL_DAY - 120);
        assertThat(profiles.get(free).availableMinutes()).isEqualTo(FULL_DAY);
        assertThat(profiles.get(busy).availableMinutes()).isLessThan(profiles.get(free).availableMinutes());
        // 수업 외 일정(F-03)은 P1이라 시험 주간은 항상 false다
        assertThat(profiles.values()).allMatch(p -> !p.examWeek());
    }

    @Test
    @DisplayName("스킬이 AssigneeProfile.skills에 들어가고, 스킬이 없는 활성 팀원도 빈 Set으로 후보에 남는다")
    void skillsAreCarried() {
        long skilled = VoteRows.member(jdbc, room, "스킬팀원", "ACTIVE");
        long plain = VoteRows.member(jdbc, room, "무스킬팀원", "ACTIVE");
        skill(userOf(skilled), "java");
        skill(userOf(skilled), "design");

        Map<Long, AssigneeProfile> profiles = byMember(adapter.findActiveProfiles(room, MON_2200_KST));

        assertThat(profiles.get(skilled).skills()).isEqualTo(Set.of("java", "design"));
        assertThat(profiles).containsKey(plain);
        assertThat(profiles.get(plain).skills()).isEmpty();
    }

    @Test
    @DisplayName("LEFT 팀원과 ACTIVE가 아닌 사용자(탈퇴)는 후보에서 빠진다")
    void leftMemberAndInactiveUserAreExcluded() {
        long active = VoteRows.member(jdbc, room, "활성", "ACTIVE");
        long left = VoteRows.member(jdbc, room, "나간팀원", "LEFT");
        long withdrawn = VoteRows.member(jdbc, room, "탈퇴팀원", "ACTIVE");
        jdbc.update("update users set status = 'WITHDRAWN' where id = ?", userOf(withdrawn));

        List<Long> ids = ids(adapter.findActiveProfiles(room, MON_2200_KST));

        assertThat(ids).contains(active).doesNotContain(left, withdrawn);
    }

    @Test
    @DisplayName("다른 방 팀원은 후보에 섞이지 않는다")
    void otherRoomIsNotMixedIn() {
        long mine = VoteRows.member(jdbc, room, "우리방팀원", "ACTIVE");
        long other = VoteRows.room(jdbc);
        clock.setRoomNow(other, MON_0900_KST);
        clock.setRoomZone(other, SEOUL);
        long stranger = VoteRows.member(jdbc, other, "남의방팀원", "ACTIVE");

        List<Long> ids = ids(adapter.findActiveProfiles(room, MON_2200_KST));

        assertThat(ids).contains(mine).doesNotContain(stranger);
        assertThat(ids).doesNotContainAnyElementsOf(ids(adapter.findActiveProfiles(other, MON_2200_KST)));
    }

    @Test
    @DisplayName("초안(DRAFT) 시간표와 보관(ARCHIVED) 시간표의 수업은 바쁨으로 세지 않는다")
    void nonConfirmedTimetablesAreIgnored() {
        long member = VoteRows.member(jdbc, room, "초안팀원", "ACTIVE");
        long user = userOf(member);
        weeklyClass(user, timetable(user, "DRAFT", 2), 1, "10:00", "12:00");
        weeklyClass(user, timetable(user, "ARCHIVED", 3), 1, "13:00", "15:00");

        Map<Long, AssigneeProfile> profiles = byMember(adapter.findActiveProfiles(room, MON_2200_KST));

        assertThat(profiles.get(member).availableMinutes()).isEqualTo(FULL_DAY);
    }

    @Test
    @DisplayName("until이 방의 지금보다 이전이면 모든 후보의 가용 분이 0이다")
    void pastUntilIsZero() {
        VoteRows.member(jdbc, room, "과거팀원", "ACTIVE");

        List<AssigneeProfile> profiles = adapter.findActiveProfiles(room, MON_0900_KST.minusSeconds(3600));

        assertThat(profiles).isNotEmpty();
        assertThat(profiles).allMatch(p -> p.availableMinutes() == 0);
    }

    @Test
    @DisplayName("하루는 UTC가 아니라 방 시간대(Asia/Seoul) 기준으로 센다")
    void daysAreCountedInRoomZone() {
        long member = VoteRows.member(jdbc, room, "시간대팀원", "ACTIVE");
        // 지금 월요일 23:00 KST(14:00Z), 마감 화요일 13:00 KST(04:00Z).
        // 방 시간대로는 월요일 창이 이미 끝났고 화요일 09:00~13:00(240분)만 남는다.
        // UTC로 세면 월요일 14:00~22:00Z 같은 엉뚱한 구간이 섞여 값이 달라진다.
        clock.setRoomNow(room, Instant.parse("2026-12-14T14:00:00Z"));

        Map<Long, AssigneeProfile> profiles =
                byMember(adapter.findActiveProfiles(room, Instant.parse("2026-12-15T04:00:00Z")));

        assertThat(profiles.get(member).availableMinutes()).isEqualTo(240);
    }

    @Test
    @DisplayName("후보는 memberId 오름차순으로 나온다")
    void orderedByMemberId() {
        VoteRows.member(jdbc, room, "다다", "ACTIVE");
        VoteRows.member(jdbc, room, "가가", "ACTIVE");
        VoteRows.member(jdbc, room, "나나", "ACTIVE");

        List<Long> ids = ids(adapter.findActiveProfiles(room, MON_2200_KST));

        assertThat(ids).hasSizeGreaterThanOrEqualTo(4).isSorted();
    }

    @Test
    @DisplayName("담당 후보 포트의 실제 빈은 이 어댑터뿐이고 '사용 불가(503)' 임시 어댑터는 빈이 아니다")
    void unavailableAdapterIsGone() {
        Map<String, AssigneeCandidatePort> beans = context.getBeansOfType(AssigneeCandidatePort.class);

        assertThat(beans.values()).noneMatch(b -> b.getClass().getSimpleName().startsWith("UnavailableAssignee"));
        assertThat(beans.values()).anyMatch(b -> b instanceof RoomAssigneeCandidateAdapter);
    }

    // ---- 시드와 변환 도우미 ----

    private Map<Long, AssigneeProfile> byMember(List<AssigneeProfile> profiles) {
        return profiles.stream().collect(Collectors.toMap(AssigneeProfile::memberId, p -> p));
    }

    private List<Long> ids(List<AssigneeProfile> profiles) {
        return profiles.stream().map(AssigneeProfile::memberId).toList();
    }

    private long userOf(long memberId) {
        return jdbc.queryForObject("select user_id from room_members where id = ?", Long.class, memberId);
    }

    private void skill(long userId, String key) {
        jdbc.update("insert into user_skills (user_id, skill_key) values (?, ?)", userId, key);
    }

    private long timetable(long userId, String state, int version) {
        return jdbc.queryForObject("insert into timetables (user_id, version, state, created_at, updated_at) "
                + "values (?, ?, ?, now(), now()) returning id", Long.class, userId, version, state);
    }

    private void weeklyClass(long userId, long timetableId, int dayOfWeek, String start, String end) {
        jdbc.update("insert into schedule_events (user_id, timetable_id, kind, title, recurrence, day_of_week, "
                + "start_time, end_time, timezone, created_at, updated_at) values (?, ?, 'CLASS', '수업', 'WEEKLY', ?, "
                + "cast(? as time), cast(? as time), 'Asia/Seoul', now(), now())", userId, timetableId, dayOfWeek,
                start, end);
    }
}
