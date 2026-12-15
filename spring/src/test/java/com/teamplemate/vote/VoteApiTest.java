/* A066~A068 투표 목록·상세·투표 API의 권한, 마감, 방 분리, 익명성을 확인한다. */
package com.teamplemate.vote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.shared.port.OpenedVote;
import com.teamplemate.vote.entity.VoteKind;
import com.teamplemate.vote.service.NewVote;
import com.teamplemate.vote.service.VoteService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class VoteApiTest {

    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");
    private static final Instant CLOSES = Instant.parse("2026-12-16T00:00:00Z");

    private final JsonMapper json = new JsonMapper();

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private VoteService votes;
    @Autowired
    private FakeCurrentMemberPort currentMember;
    @Autowired
    private FakeRoomClockPort clock;

    private MockMvc mvc;
    private long roomId;
    private long owner;
    private long mate;

    @BeforeEach
    void seed() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        VoteRows.clear(jdbc);
        currentMember.clear();
        clock.clear();
        roomId = VoteRows.room(jdbc);
        owner = VoteRows.owner(jdbc, roomId);
        mate = VoteRows.member(jdbc, roomId, "나영", "ACTIVE");
        clock.setRoomNow(roomId, NOW);
        currentMember.signIn(roomId, mate, false);
    }

    @Test
    @DisplayName("마감 전에는 표를 바꿀 수 있고 집계와 내 선택만 보인다")
    void ballotCanBeChangedBeforeClose() throws Exception {
        OpenedVote vote = openVote(roomId);
        long first = vote.options().get(0).optionId();
        long second = vote.options().get(1).optionId();

        assertThat(cast(roomId, vote.voteId(), first).getStatus()).isEqualTo(200);
        Map<String, Object> body = body(cast(roomId, vote.voteId(), second));

        assertThat(body.get("myOptionId")).isEqualTo(String.valueOf(second));
        assertThat(counts(body)).containsExactly(0, 1);
        assertThat(jdbc.queryForObject("select count(*) from ballots", Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("투표를 만든 뒤에 들어온 팀원은 투표할 수 없다")
    void ineligibleMemberIsForbidden() throws Exception {
        OpenedVote vote = openVote(roomId);
        long late = VoteRows.member(jdbc, roomId, "다영", "ACTIVE");
        currentMember.signIn(roomId, late, false);

        assertThat(cast(roomId, vote.voteId(), vote.options().get(0).optionId()).getStatus()).isEqualTo(403);
    }

    @Test
    @DisplayName("마감 시각부터는 스케줄러가 돌기 전이라도 409이고 상태는 CLOSED로 보인다")
    void ballotAfterCloseIsRejected() throws Exception {
        OpenedVote vote = openVote(roomId);
        clock.setRoomNow(roomId, CLOSES);

        MockHttpServletResponse response = cast(roomId, vote.voteId(), vote.options().get(0).optionId());

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(body(response).get("code")).isEqualTo("INVALID_STATE");
        assertThat(jdbc.queryForObject("select count(*) from ballots", Integer.class)).isZero();
        assertThat(body(fetch(roomId, "/" + vote.voteId())).get("status")).isEqualTo("CLOSED");
    }

    @Test
    @DisplayName("다른 방의 투표는 404, 다른 투표의 선택지는 400")
    void otherRoomVoteIsHidden() throws Exception {
        long otherRoom = VoteRows.room(jdbc);
        OpenedVote foreign = openVote(otherRoom);
        OpenedVote mine = openVote(roomId);

        assertThat(fetch(roomId, "/" + foreign.voteId()).getStatus()).isEqualTo(404);
        assertThat(cast(roomId, foreign.voteId(), foreign.options().get(0).optionId()).getStatus()).isEqualTo(404);
        assertThat(cast(roomId, mine.voteId(), foreign.options().get(0).optionId()).getStatus()).isEqualTo(400);
    }

    @Test
    @DisplayName("목록은 최신순이고 커서로 이어 읽는다")
    void listIsNewestFirstWithCursor() throws Exception {
        OpenedVote first = openVote(roomId);
        OpenedVote second = openVote(roomId);

        Map<String, Object> page = body(fetch(roomId, "?limit=1"));
        assertThat(ids(page)).containsExactly(String.valueOf(second.voteId()));
        Map<String, Object> next = body(fetch(roomId, "?limit=1&cursor=" + page.get("nextCursor")));
        assertThat(ids(next)).containsExactly(String.valueOf(first.voteId()));
        assertThat(next.get("nextCursor")).isNull();
        assertThat(fetch(roomId, "?limit=0").getStatus()).isEqualTo(400);
    }

    @Test
    @DisplayName("응답에는 openapi Vote 필드만 있고 투표자를 알 수 있는 값이 없다")
    @SuppressWarnings("unchecked")
    void responseHasNoVoterIdentity() throws Exception {
        OpenedVote vote = openVote(roomId);
        cast(roomId, vote.voteId(), vote.options().get(0).optionId());

        Map<String, Object> body = body(fetch(roomId, "/" + vote.voteId()));

        assertThat(body).containsOnlyKeys("id", "roomId", "kind", "title", "status", "closesAt", "options",
                "myOptionId", "winningOptionId", "needsOwnerResolution");
        assertThat(((List<Map<String, Object>>) body.get("options")).getFirst())
                .containsOnlyKeys("id", "label", "action", "count");
    }

    private OpenedVote openVote(long room) {
        long taskId = VoteRows.task(jdbc, room, "발표 자료");
        return votes.open(new NewVote(room, VoteKind.REASSIGN, taskId, null, "‘발표 자료’ 재배분", CLOSES,
                List.of(new NewVote.NewOption("미루기", "POSTPONE", Map.of("newDueAt", "2026-12-20T00:00:00Z")),
                        new NewVote.NewOption("넘기기", "HANDOVER", Map.of("targetMemberId", owner)))));
    }

    private MockHttpServletResponse fetch(long room, String suffix) throws Exception {
        return mvc.perform(get("/api/v1/rooms/" + room + "/votes" + suffix)).andReturn().getResponse();
    }

    private MockHttpServletResponse cast(long room, long voteId, long optionId) throws Exception {
        return mvc.perform(put("/api/v1/rooms/" + room + "/votes/" + voteId + "/ballots/me")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"optionId\":\"" + optionId + "\"}")).andReturn().getResponse();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> body(MockHttpServletResponse response) throws Exception {
        return json.readValue(response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8), Map.class);
    }

    @SuppressWarnings("unchecked")
    private List<Integer> counts(Map<String, Object> body) {
        return ((List<Map<String, Object>>) body.get("options")).stream().map(o -> (Integer) o.get("count")).toList();
    }

    @SuppressWarnings("unchecked")
    private List<String> ids(Map<String, Object> page) {
        return ((List<Map<String, Object>>) page.get("items")).stream().map(o -> (String) o.get("id")).toList();
    }
}
