/*
 * 회의 테이블의 DB 제약(ERD meetings, meeting_participants, meeting_minutes, meeting_speakers, utterances,
 * votes.meeting_id)을 고정한다. 코드가 아니라 DB가 중복·잘못된 상태값을 막는다는 것을 확인한다.
 */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.meeting.entity.Decision;
import com.teamplemate.meeting.entity.DecisionStatus;
import com.teamplemate.meeting.entity.MeetingMinutes;
import com.teamplemate.meeting.entity.MinutesState;
import com.teamplemate.meeting.repository.DecisionRepository;
import com.teamplemate.meeting.repository.MeetingMinutesRepository;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import com.teamplemate.vote.VoteRows;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
@Import(PostgresTestConfig.class)
class MeetingSchemaTest {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MeetingMinutesRepository minutesRepository;

    @Autowired
    private DecisionRepository decisionRepository;

    private long roomId;
    private long memberId;
    private long meetingId;

    @BeforeEach
    void seed() {
        // rooms를 cascade로 비우므로 meetings 이하 테이블도 함께 비워진다
        VoteRows.clear(jdbc);
        roomId = VoteRows.room(jdbc);
        memberId = VoteRows.member(jdbc, roomId, "가영", "ACTIVE");
        meetingId = meeting("DRAFT");
    }

    @Test
    @DisplayName("회의록은 회의마다 하나만 가진다")
    void oneMinutesPerMeeting() {
        minutes(meetingId, "DRAFT");

        assertThatThrownBy(() -> minutes(meetingId, "DRAFT")).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("같은 회의에 같은 팀원을 참석자로 두 번 넣을 수 없다")
    void oneParticipantPerMember() {
        participant(meetingId, memberId);

        assertThatThrownBy(() -> participant(meetingId, memberId))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("같은 회의에 같은 화자 코드를 두 번 넣을 수 없다")
    void oneSpeakerKeyPerMeeting() {
        speaker(meetingId, "SPEAKER_00");

        assertThatThrownBy(() -> speaker(meetingId, "SPEAKER_00"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("같은 회의에 같은 발언 순번을 두 번 넣을 수 없다")
    void oneSequencePerMeeting() {
        long speakerId = speaker(meetingId, "SPEAKER_00");
        utterance(meetingId, speakerId, 0);

        assertThatThrownBy(() -> utterance(meetingId, speakerId, 0))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("회의 상태는 정해진 값만 저장한다")
    void unknownMeetingStatusIsRejected() {
        assertThatThrownBy(() -> meeting("DONE")).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("회의록 상태는 DRAFT, CONFIRMED만 저장한다")
    void unknownMinutesStateIsRejected() {
        assertThatThrownBy(() -> minutes(meetingId, "PUBLISHED"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("화자 매핑 출처와 결정 상태는 정해진 값만 저장한다")
    void unknownSpeakerSourceAndDecisionStatusAreRejected() {
        assertThatThrownBy(() -> jdbc.update("insert into meeting_speakers (meeting_id, speaker_key, mapping_source, "
                + "created_at, updated_at) values (?, 'S', 'GUESS', now(), now())", meetingId))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("insert into decisions (meeting_id, text, status, source_utterance_ids, "
                + "confirmed, created_at, updated_at) values (?, '결정', 'MAYBE', '[]'::jsonb, false, now(), now())",
                meetingId)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("회의 시간 투표에는 회의가 있어야 하고, 있는 회의만 가리킬 수 있다")
    void meetingTimeVoteNeedsExistingMeeting() {
        assertThatThrownBy(() -> meetingVote(null)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> meetingVote(meetingId + 999)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("회의록·결정의 jsonb 컬럼이 JPA로 배열 그대로 저장되고 확정이 DB에 반영된다")
    void jsonbRoundTripAndConfirm() {
        MeetingMinutes saved = minutesRepository.saveAndFlush(MeetingMinutes.draft(meetingId, "요약",
                List.of(Map.of("key", "a", "title", "발표 자료"))));
        Decision decision = decisionRepository.saveAndFlush(
                Decision.of(meetingId, "결정", DecisionStatus.DECIDED, null, List.of(1L, 2L)));

        MeetingMinutes loaded = minutesRepository.findById(saved.getId()).orElseThrow();
        loaded.confirm(memberId, Instant.parse("2026-12-15T00:00:00Z"));
        minutesRepository.saveAndFlush(loaded);

        assertThat(jdbc.queryForObject("select jsonb_typeof(task_candidates) from meeting_minutes", String.class))
                .isEqualTo("array");
        assertThat(jdbc.queryForObject("select jsonb_typeof(source_utterance_ids) from decisions where id = ?",
                String.class, decision.getId())).isEqualTo("array");
        assertThat(jdbc.queryForObject("select state from meeting_minutes", String.class))
                .isEqualTo(MinutesState.CONFIRMED.name());
    }

    private long meeting(String status) {
        return jdbc.queryForObject("insert into meetings (room_id, status, version, created_at, updated_at) "
                + "values (?, ?, 0, now(), now()) returning id", Long.class, roomId, status);
    }

    private void minutes(long meeting, String state) {
        jdbc.update("insert into meeting_minutes (meeting_id, summary, task_candidates, state, version, created_at, "
                + "updated_at) values (?, '요약', '[]'::jsonb, ?, 0, now(), now())", meeting, state);
    }

    private void participant(long meeting, long member) {
        jdbc.update("insert into meeting_participants (meeting_id, member_id, created_at, updated_at) "
                + "values (?, ?, now(), now())", meeting, member);
    }

    private long speaker(long meeting, String key) {
        return jdbc.queryForObject("insert into meeting_speakers (meeting_id, speaker_key, mapping_source, "
                + "created_at, updated_at) values (?, ?, 'UNMAPPED', now(), now()) returning id", Long.class,
                meeting, key);
    }

    private void utterance(long meeting, long speakerId, int sequence) {
        jdbc.update("insert into utterances (meeting_id, speaker_id, start_ms, end_ms, text, sequence, created_at, "
                + "updated_at) values (?, ?, 0, 1000, '발언', ?, now(), now())", meeting, speakerId, sequence);
    }

    private void meetingVote(Long meeting) {
        jdbc.update("insert into votes (room_id, kind, meeting_id, title, status, closes_at, version, created_at, "
                + "updated_at) values (?, 'MEETING_TIME', ?, '시간', 'OPEN', now(), 0, now(), now())", roomId, meeting);
    }
}
