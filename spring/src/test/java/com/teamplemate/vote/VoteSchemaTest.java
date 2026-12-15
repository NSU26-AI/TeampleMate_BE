/* 투표 테이블의 DB 제약(ERD votes·vote_options·ballots)을 고정한다. */
package com.teamplemate.vote;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teamplemate.PostgresTestConfig;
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
class VoteSchemaTest {

    @Autowired
    private JdbcTemplate jdbc;

    private long roomId;
    private long memberId;
    private long taskId;

    @BeforeEach
    void seed() {
        VoteRows.clear(jdbc);
        roomId = VoteRows.room(jdbc);
        memberId = VoteRows.member(jdbc, roomId, "가영", "ACTIVE");
        taskId = VoteRows.task(jdbc, roomId, "발표 자료");
    }

    @Test
    @DisplayName("한 사람은 한 투표에 표 하나만 가진다")
    void oneBallotPerMember() {
        long voteId = vote("REASSIGN", taskId, "OPEN");
        long optionId = option(voteId);
        ballot(voteId, optionId);

        assertThatThrownBy(() -> ballot(voteId, optionId)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("다른 투표의 선택지에는 표를 낼 수 없다")
    void ballotOptionBelongsToSameVote() {
        long first = vote("REASSIGN", taskId, "OPEN");
        long second = vote("REASSIGN", taskId, "OPEN");
        long secondOption = option(second);

        assertThatThrownBy(() -> ballot(first, secondOption)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("재배분 투표에는 할 일이 있어야 한다")
    void reassignNeedsTask() {
        assertThatThrownBy(() -> vote("REASSIGN", null, "OPEN")).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("상태는 OPEN, CLOSED, APPLIED, CANCELLED만 저장한다")
    void unknownStatusIsRejected() {
        assertThatThrownBy(() -> vote("REASSIGN", taskId, "DRAFT"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private long vote(String kind, Long task, String status) {
        return jdbc.queryForObject("insert into votes (room_id, kind, task_id, title, status, closes_at, version, "
                + "created_at, updated_at) values (?, ?, ?, '제목', ?, now(), 0, now(), now()) returning id",
                Long.class, roomId, kind, task, status);
    }

    private long option(long voteId) {
        return jdbc.queryForObject("insert into vote_options (vote_id, label, action, parameters, position, "
                + "created_at, updated_at) values (?, '선택', 'POSTPONE', '{}'::jsonb, 0, now(), now()) returning id",
                Long.class, voteId);
    }

    private void ballot(long voteId, long optionId) {
        jdbc.update("insert into ballots (vote_id, member_id, option_id, cast_at, created_at, updated_at) "
                + "values (?, ?, ?, now(), now(), now())", voteId, memberId, optionId);
    }
}
