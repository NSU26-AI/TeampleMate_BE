/*
 * 실제 MeetingCandidateAdapter(meeting_candidates 읽기)를 거쳐 A041 → 투표 결과 → A042가 이어지는지 확인한다.
 * 컨텍스트의 포트는 Fake(@Primary)라서, 이 테스트는 어댑터와 서비스를 직접 주입받아 짝지어 쓴다.
 */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.meeting.dto.MeetingConfirm;
import com.teamplemate.meeting.dto.MeetingResponse;
import com.teamplemate.meeting.dto.MeetingVoteInput;
import com.teamplemate.meeting.entity.MeetingCandidate;
import com.teamplemate.meeting.port.MeetingCandidateAdapter;
import com.teamplemate.meeting.port.MeetingCandidatePort.Candidate;
import com.teamplemate.meeting.repository.MeetingCandidateRepository;
import com.teamplemate.meeting.repository.MeetingRepository;
import com.teamplemate.meeting.service.MeetingConfirmService;
import com.teamplemate.meeting.service.MeetingTimeVoteService;
import com.teamplemate.shared.dto.VoteResponse;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.port.CurrentMemberPort.CurrentMember;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.vote.VoteRows;
import com.teamplemate.vote.service.BallotService;
import com.teamplemate.vote.service.VoteCloser;
import com.teamplemate.vote.service.VoteQueryService;
import com.teamplemate.vote.service.VoteService;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = "teamplemate.vote.close-cron=-")
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class MeetingCandidateAdapterTest {

    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");
    private static final Instant CLOSES = Instant.parse("2026-12-15T12:00:00Z");
    private static final Instant STARTS = Instant.parse("2026-12-16T01:00:00Z");
    private static final Instant ENDS = Instant.parse("2026-12-16T02:00:00Z");
    private static final Instant EXPIRES = Instant.parse("2026-12-16T00:00:00Z");

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private MeetingCandidateAdapter adapter;
    @Autowired
    private MeetingCandidateRepository candidateRows;
    @Autowired
    private MeetingRepository meetings;
    @Autowired
    private FakeRoomClockPort clock;
    @Autowired
    private VoteService votes;
    @Autowired
    private VoteQueryService queries;
    @Autowired
    private IdempotencyService idempotency;
    @Autowired
    private MeetingConfirmService confirmation;
    @Autowired
    private BallotService ballots;
    @Autowired
    private VoteCloser closer;

    private long roomId;
    private long owner;
    private long mate;
    private long meetingId;
    private long candidateId;
    // 컨텍스트의 포트(Fake) 대신 실제 어댑터를 쓰는 서비스
    private MeetingTimeVoteService timeVotes;

    @BeforeEach
    void seed() {
        VoteRows.clear(jdbc);
        jdbc.execute("truncate table idempotency_records, decisions, meeting_agenda_items, meetings restart identity cascade");
        clock.clear();
        roomId = VoteRows.room(jdbc);
        owner = VoteRows.owner(jdbc, roomId);
        mate = VoteRows.member(jdbc, roomId, "나영", "ACTIVE");
        meetingId = meeting(roomId);
        candidateId = candidateRows.save(MeetingCandidate.of(meetingId, STARTS, ENDS, MeetingCandidate.Relaxation.NONE,
                null, null, "v1", EXPIRES)).getId();
        clock.setRoomNow(roomId, NOW);
        clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
        timeVotes = new MeetingTimeVoteService(meetings, adapter, clock, votes, queries, idempotency);
    }

    @Test
    @DisplayName("어댑터는 이 방의 이 회의 후보만 돌려주고, 다른 방·다른 회의·없는 후보는 뺀다")
    void adapterReturnsOnlyCandidatesOfThisMeeting() {
        long otherMeeting = meeting(roomId);
        long otherCandidate = candidateRows.save(MeetingCandidate.of(otherMeeting, STARTS, ENDS,
                MeetingCandidate.Relaxation.NONE, null, null, "v1", EXPIRES)).getId();
        long foreignRoom = VoteRows.room(jdbc);

        List<Candidate> found = adapter.find(roomId, meetingId, List.of(candidateId, otherCandidate, 99999L));

        assertThat(found).singleElement().satisfies(c -> {
            assertThat(c.id()).isEqualTo(candidateId);
            assertThat(c.startsAt()).isEqualTo(STARTS);
            assertThat(c.endsAt()).isEqualTo(ENDS);
            assertThat(c.relaxation()).isEqualTo("NONE");
            assertThat(c.expiresAt()).isEqualTo(EXPIRES);
        });
        assertThat(adapter.find(foreignRoom, meetingId, List.of(candidateId))).isEmpty();
    }

    @Test
    @DisplayName("실제 후보로 투표를 열고 결과를 반영해 확정하며, 다른 회의의 후보는 404")
    void realCandidatesFlowThroughVoteToConfirmation() {
        long otherMeeting = meeting(roomId);
        long otherCandidate = candidateRows.save(MeetingCandidate.of(otherMeeting, STARTS, ENDS,
                MeetingCandidate.Relaxation.NONE, null, null, "v1", EXPIRES)).getId();
        CurrentMember member = new CurrentMember(mate, false);

        assertThatThrownBy(() -> timeVotes.create(roomId, meetingId, member, "k-0",
                new MeetingVoteInput(List.of(String.valueOf(otherCandidate)), CLOSES)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));

        VoteResponse vote = timeVotes.create(roomId, meetingId, member, "k-1",
                new MeetingVoteInput(List.of(String.valueOf(candidateId)), CLOSES));
        assertThat(vote.options()).singleElement().satisfies(o -> assertThat(o.label()).isEqualTo("12/16(수) 10:00–11:00"));
        ballots.cast(roomId, Long.parseLong(vote.id()), mate, Long.parseLong(vote.options().getFirst().id()));
        clock.setRoomNow(roomId, CLOSES);
        closer.process(roomId);

        MeetingResponse confirmed = confirmation.confirm(roomId, meetingId, new CurrentMember(owner, true), "c-1",
                new MeetingConfirm(3, "강의실", List.of()));
        assertThat(confirmed.status()).isEqualTo("SCHEDULED");
        assertThat(confirmed.startsAt()).isEqualTo(STARTS);
        assertThat(confirmed.endsAt()).isEqualTo(ENDS);
    }

    private long meeting(long room) {
        return jdbc.queryForObject("insert into meetings (room_id, status, version, created_at, updated_at) "
                + "values (?, 'DRAFT', 1, now(), now()) returning id", Long.class, room);
    }
}
