/*
 * 확정된 회의록의 기억 색인(MemoryIndexService)을 확인한다(이슈 #91 Task 9).
 *
 * 막으려는 문제: 미확정 회의록의 결정이 검색에 나오는 것, 확정이 롤백됐는데 색인이 남는 것,
 * 임베딩 서버 장애가 확정을 되돌리거나 예외를 밖으로 던지는 것(AFTER_COMMIT이라 확정은 이미 끝났다),
 * 재색인이 옛 청크를 남기거나 unique 제약에 걸리는 것, 한 발언이 여러 결정의 근거일 때 청크가 중복되는 것.
 * 임베딩은 FakeEmbeddingClient(글자 수 기반 원-핫 벡터)가 대신한다.
 */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.meeting.port.FakeEmbeddingClient;
import com.teamplemate.meeting.service.MeetingCreationService;
import com.teamplemate.meeting.service.MemoryIndexService;
import com.teamplemate.meeting.service.MinutesConfirmedEvent;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.vote.VoteRows;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class MemoryIndexTest {

    private static final Instant STARTS = Instant.parse("2026-12-16T01:00:00Z");
    private static final Instant ENDS = Instant.parse("2026-12-16T02:00:00Z");

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private MeetingCreationService creation;
    @Autowired
    private MemoryIndexService index;
    @Autowired
    private FakeEmbeddingClient embeddings;
    @Autowired
    private FakeCurrentMemberPort currentMember;
    @Autowired
    private FakeRoomClockPort clock;
    @Autowired
    private ApplicationEventPublisher publisher;
    @Autowired
    private PlatformTransactionManager transactionManager;

    private MockMvc mvc;
    private long roomId;
    private long owner;
    private long meetingId;
    private long speakerId;
    private long u1;
    private long u2;

    @BeforeEach
    void seed() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        VoteRows.clear(jdbc);
        currentMember.clear();
        clock.clear();
        embeddings.clear();
        roomId = VoteRows.room(jdbc);
        owner = VoteRows.owner(jdbc, roomId);
        meetingId = creation.createScheduled(roomId, STARTS, ENDS, List.of(owner));
        clock.setRoomNow(roomId, STARTS);
        clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
        currentMember.signIn(roomId, owner, true);
        speakerId = jdbc.queryForObject("insert into meeting_speakers (meeting_id, speaker_key, mapping_source, "
                + "created_at, updated_at) values (?, 'SPEAKER_00', 'UNMAPPED', now(), now()) returning id",
                Long.class, meetingId);
        u1 = utterance(0, "발표는 금요일에 하자");
        u2 = utterance(1, "자료는 내가 만들게");
        jdbc.update("insert into meeting_minutes (meeting_id, summary, task_candidates, state, version, "
                + "created_at, updated_at) values (?, '요약', '[]'::jsonb, 'DRAFT', 1, now(), now())", meetingId);
    }

    @Test
    @DisplayName("확정하면 확정된 결정은 DECISION, 그 근거 발언은 UTTERANCE 청크로 저장된다(회의록 version 포함)")
    void indexesOnConfirm() throws Exception {
        long d1 = decision("발표는 금요일", "[" + u1 + "," + u2 + "]");
        long d2 = decision("자료는 나영이 만든다", "[" + u2 + "]");

        MockHttpServletResponse res = confirm();

        assertThat(res.getStatus()).isEqualTo(200);
        List<Map<String, Object>> rows = jdbc.queryForList("select * from memory_chunks order by source_type, source_id");
        // 결정 2건 + 발언 2건. u2는 두 결정의 근거지만 청크는 한 번만 만든다
        assertThat(rows).hasSize(4);
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.get("room_id")).isEqualTo(roomId);
            assertThat(row.get("meeting_id")).isEqualTo(meetingId);
            assertThat(row.get("embedding_model")).isEqualTo(FakeEmbeddingClient.DEFAULT_MODEL);
            // 확정 시점의 회의록 version(확정하면 1에서 올라간다). 그 값이 청크에 보존된다
            assertThat(row.get("version")).isEqualTo(
                    jdbc.queryForObject("select version from meeting_minutes where meeting_id = ?", Integer.class,
                            meetingId));
        });
        assertThat(rows.stream().filter(r -> "DECISION".equals(r.get("source_type")))
                .map(r -> r.get("source_id"))).containsExactlyInAnyOrder(d1, d2);
        assertThat(rows.stream().filter(r -> "UTTERANCE".equals(r.get("source_type")))
                .map(r -> r.get("text"))).containsExactlyInAnyOrder("발표는 금요일에 하자", "자료는 내가 만들게");
    }

    @Test
    @DisplayName("미결(DEFERRED) 결정은 확정돼도 색인하지 않고, 그 결정만의 근거 발언도 색인하지 않는다(결정된 것만 기억한다)")
    void deferredDecisionIsNotIndexed() throws Exception {
        long decided = decision("발표는 금요일", "[" + u1 + "]");
        long deferred = decision("다음 모임 장소는 나중에", "[" + u2 + "]");
        jdbc.update("update decisions set status = 'DEFERRED' where id = ?", deferred);

        assertThat(confirm().getStatus()).isEqualTo(200);

        List<Map<String, Object>> rows = jdbc.queryForList("select source_type, source_id, text from memory_chunks");
        assertThat(rows).hasSize(2);
        assertThat(rows.stream().filter(r -> "DECISION".equals(r.get("source_type"))).map(r -> r.get("source_id")))
                .containsExactly(decided);
        // u2는 미결 결정의 근거뿐이라 청크가 없다
        assertThat(rows.stream().filter(r -> "UTTERANCE".equals(r.get("source_type"))).map(r -> r.get("text")))
                .containsExactly("발표는 금요일에 하자");
    }

    @Test
    @DisplayName("미확정(DRAFT) 회의록의 결정은 색인하지 않는다")
    void draftIsNotIndexed() {
        decision("발표는 금요일", "[" + u1 + "]");

        // 이벤트만 발행해도(확정 안 된 결정) 아무 청크도 만들지 않는다
        commitEvent();

        assertThat(chunkCount()).isZero();
        assertThat(embeddings.requests).isEmpty();
    }

    @Test
    @DisplayName("확정 트랜잭션이 롤백되면 이벤트가 처리되지 않아 색인이 없다")
    void rollbackLeavesNoChunks() {
        decision("발표는 금요일", "[" + u1 + "]");
        jdbc.update("update decisions set confirmed = true");

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            publisher.publishEvent(new MinutesConfirmedEvent(meetingId, roomId));
            status.setRollbackOnly();
        });

        assertThat(chunkCount()).isZero();
    }

    @Test
    @DisplayName("임베딩이 실패해도 확정은 유지되고 예외는 밖으로 나가지 않으며 청크는 없다")
    void embeddingFailureKeepsConfirmation() throws Exception {
        decision("발표는 금요일", "[" + u1 + "]");
        embeddings.fail(new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE));

        MockHttpServletResponse res = confirm();

        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select state from meeting_minutes where meeting_id = ?", String.class,
                meetingId)).isEqualTo("CONFIRMED");
        assertThat(chunkCount()).isZero();
    }

    @Test
    @DisplayName("재색인은 이전 청크를 지우고 새로 만든다. 실패하면 이전 청크를 남긴다")
    void reindexReplaces() throws Exception {
        decision("발표는 금요일", "[" + u1 + "]");
        confirm();
        assertThat(chunkCount()).isEqualTo(2);
        jdbc.update("update decisions set text = '발표는 월요일'");
        embeddings.setModel("fake-embed-2");

        index.reindexMeeting(meetingId);

        List<Map<String, Object>> rows = jdbc.queryForList("select * from memory_chunks");
        assertThat(rows).hasSize(2);
        assertThat(rows).allSatisfy(row -> assertThat(row.get("embedding_model")).isEqualTo("fake-embed-2"));
        assertThat(rows.stream().map(r -> r.get("text"))).contains("발표는 월요일").doesNotContain("발표는 금요일");

        // 임베딩이 실패하면 예외를 던지고 직전 청크는 그대로 남는다(지운 뒤 실패해서 기억이 사라지지 않게)
        embeddings.fail(new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE));
        assertThatThrownBy(() -> index.reindexMeeting(meetingId)).isInstanceOf(ApiException.class);
        assertThat(chunkCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("같은 이벤트가 다시 와도 unique 위반 없이 청크가 늘지 않는다")
    void sameEventTwiceIsHarmless() throws Exception {
        decision("발표는 금요일", "[" + u1 + "]");
        confirm();

        commitEvent();
        commitEvent();

        assertThat(chunkCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("다른 회의의 발언 ID가 근거로 섞여 있어도 이 회의 발언만 색인한다")
    void foreignUtteranceIgnored() throws Exception {
        long other = creation.createScheduled(roomId, STARTS.plusSeconds(86400), ENDS.plusSeconds(86400), List.of(owner));
        long otherSpeaker = jdbc.queryForObject("insert into meeting_speakers (meeting_id, speaker_key, "
                + "mapping_source, created_at, updated_at) values (?, 'SPEAKER_00', 'UNMAPPED', now(), now()) "
                + "returning id", Long.class, other);
        long foreign = jdbc.queryForObject("insert into utterances (meeting_id, speaker_id, start_ms, end_ms, text, "
                + "sequence, created_at, updated_at) values (?, ?, 0, 1, '남의 회의 발언', 0, now(), now()) "
                + "returning id", Long.class, other, otherSpeaker);
        decision("발표는 금요일", "[" + u1 + "," + foreign + "]");

        confirm();

        assertThat(jdbc.queryForList("select text from memory_chunks where source_type = 'UTTERANCE'",
                String.class)).containsExactly("발표는 금요일에 하자");
    }

    // ---------- 도우미 ----------

    // 확정된 결정이 있는 상태로 이벤트를 커밋하는 트랜잭션 안에서 발행한다(AFTER_COMMIT 구독자가 실행된다)
    private void commitEvent() {
        jdbc.update("update decisions set confirmed = true");
        new TransactionTemplate(transactionManager).executeWithoutResult(
                status -> publisher.publishEvent(new MinutesConfirmedEvent(meetingId, roomId)));
    }

    private MockHttpServletResponse confirm() throws Exception {
        return mvc.perform(put("/api/v1/rooms/" + roomId + "/meetings/" + meetingId + "/minutes/confirmation")
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":1,\"acceptedCandidateKeys\":[],\"existingTaskLinks\":[]}"))
                .andReturn().getResponse();
    }

    private long utterance(int sequence, String text) {
        return jdbc.queryForObject("insert into utterances (meeting_id, speaker_id, start_ms, end_ms, text, "
                + "sequence, created_at, updated_at) values (?, ?, 0, 1, ?, ?, now(), now()) returning id",
                Long.class, meetingId, speakerId, text, sequence);
    }

    private long decision(String text, String sourceIds) {
        return jdbc.queryForObject("insert into decisions (meeting_id, text, status, source_utterance_ids, "
                + "confirmed, created_at, updated_at) values (?, ?, 'DECIDED', ?::jsonb, false, now(), now()) "
                + "returning id", Long.class, meetingId, text, sourceIds);
    }

    private int chunkCount() {
        return jdbc.queryForObject("select count(*) from memory_chunks", Integer.class);
    }
}
