/* A044 안건 수정 API의 전체 교체, 권한, 버전 충돌, 방 분리를 확인한다. */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.meeting.service.MeetingCreationService;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.vote.VoteRows;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
class MeetingAgendaApiTest {

    private static final Instant STARTS = Instant.parse("2026-12-16T01:00:00Z");
    private static final Instant ENDS = Instant.parse("2026-12-16T02:00:00Z");

    private final JsonMapper json = new JsonMapper();

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private MeetingCreationService creation;
    @Autowired
    private FakeCurrentMemberPort currentMember;

    @Autowired
    private FakeRoomClockPort clock;

    private MockMvc mvc;
    private long roomId;
    private long owner;
    private long mate;
    private long meetingId;

    @BeforeEach
    void seed() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        VoteRows.clear(jdbc);
        currentMember.clear();
        clock.clear();
        roomId = VoteRows.room(jdbc);
        owner = VoteRows.owner(jdbc, roomId);
        mate = VoteRows.member(jdbc, roomId, "나영", "ACTIVE");
        meetingId = creation.createScheduled(roomId, STARTS, ENDS, List.of(owner, mate));
        clock.setRoomNow(roomId, STARTS);
        currentMember.signIn(roomId, owner, true);
    }

    @Test
    @DisplayName("방장이 안건을 보내면 전체 교체하고 요청 순서대로 저장하며 version이 오른다")
    @SuppressWarnings("unchecked")
    void ownerReplacesAgenda() throws Exception {
        MockHttpServletResponse first = patch(roomId, meetingId, 1, "발표 순서", "역할 분담");
        assertThat(first.getStatus()).isEqualTo(200);
        Map<String, Object> body = body(first);
        assertThat(body).containsOnlyKeys("id", "roomId", "status", "startsAt", "endsAt", "location", "version",
                "agendaItems");
        assertThat(body.get("id")).isEqualTo(String.valueOf(meetingId));
        assertThat(body.get("status")).isEqualTo("SCHEDULED");
        assertThat(body.get("version")).isEqualTo(2);
        List<Map<String, Object>> items = (List<Map<String, Object>>) body.get("agendaItems");
        assertThat(items).extracting(i -> i.get("text")).containsExactly("발표 순서", "역할 분담");
        assertThat(items).extracting(i -> i.get("sourceKind")).containsOnly("MANUAL");

        // 두 번째 요청은 앞의 항목을 모두 지우고 새 목록으로 바꾼다
        assertThat(patch(roomId, meetingId, 2, "마감 확인").getStatus()).isEqualTo(200);
        assertThat(jdbc.queryForList("select text from meeting_agenda_items where meeting_id = ? order by position",
                String.class, meetingId)).containsExactly("마감 확인");
    }

    @Test
    @DisplayName("오래된 version은 409 VERSION_CONFLICT이고 안건은 그대로다")
    void staleVersionConflicts() throws Exception {
        patch(roomId, meetingId, 1, "A");

        MockHttpServletResponse stale = patch(roomId, meetingId, 1, "B");

        assertThat(stale.getStatus()).isEqualTo(409);
        assertThat(body(stale).get("code")).isEqualTo("VERSION_CONFLICT");
        assertThat(jdbc.queryForList("select text from meeting_agenda_items where meeting_id = ?", String.class,
                meetingId)).containsExactly("A");
    }

    @Test
    @DisplayName("일반 팀원은 403")
    void memberIsForbidden() throws Exception {
        currentMember.signIn(roomId, mate, false);

        assertThat(patch(roomId, meetingId, 1, "A").getStatus()).isEqualTo(403);
    }

    @Test
    @DisplayName("다른 방의 회의는 404")
    void otherRoomMeetingIsHidden() throws Exception {
        long otherRoom = VoteRows.room(jdbc);
        long foreign = creation.createScheduled(otherRoom, STARTS, ENDS, List.of(VoteRows.owner(jdbc, otherRoom)));

        assertThat(patch(roomId, foreign, 1, "A").getStatus()).isEqualTo(404);
    }

    @Test
    @DisplayName("빈 안건 문구는 400")
    void blankTextIsRejected() throws Exception {
        assertThat(patch(roomId, meetingId, 1, " ").getStatus()).isEqualTo(400);
    }

    @Test
    @DisplayName("createScheduled는 SCHEDULED 회의와 참석 예정자를 만든다")
    void createScheduledStoresParticipants() {
        assertThat(jdbc.queryForObject("select status from meetings where id = ?", String.class, meetingId))
                .isEqualTo("SCHEDULED");
        assertThat(jdbc.queryForObject("select count(*) from meeting_participants where meeting_id = ?",
                Integer.class, meetingId)).isEqualTo(2);
    }

    // 같은 version을 든 두 요청이 모두 성공하면 한쪽 수정이 조용히 사라진다(분실 갱신). 정확히 하나만 이겨야 한다
    @Test
    @DisplayName("같은 version으로 동시에 보내면 하나만 200이고 나머지는 409")
    void concurrentSameVersionOnlyOneWins() throws Exception {
        int n = 4;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch ready = new CountDownLatch(n);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> results = new java.util.ArrayList<>();
        for (int i = 0; i < n; i++) {
            String text = "안건" + i;
            results.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                return patch(roomId, meetingId, 1, text).getStatus();
            }));
        }
        ready.await();
        go.countDown();
        List<Integer> statuses = new java.util.ArrayList<>();
        for (Future<Integer> f : results) {
            statuses.add(f.get());
        }
        pool.shutdown();

        assertThat(statuses.stream().filter(s -> s == 200).count()).isEqualTo(1);
        assertThat(statuses.stream().filter(s -> s == 409).count()).isEqualTo(n - 1);
        assertThat(jdbc.queryForObject("select count(*) from meeting_agenda_items where meeting_id = ?",
                Integer.class, meetingId)).isEqualTo(1);
    }

    @Test
    @DisplayName("알 수 없는 필드, version 0·누락, null 항목, 잘못된 항목 id는 400")
    void invalidBodiesAreRejected() throws Exception {
        assertThat(raw("{\"version\":1,\"items\":[],\"x\":1}").getStatus()).isEqualTo(400);
        assertThat(raw("{\"version\":1,\"items\":[{\"text\":\"a\",\"x\":1}]}").getStatus()).isEqualTo(400);
        assertThat(raw("{\"version\":0,\"items\":[]}").getStatus()).isEqualTo(400);
        assertThat(raw("{\"items\":[]}").getStatus()).isEqualTo(400);
        assertThat(raw("{\"version\":1,\"items\":[null]}").getStatus()).isEqualTo(400);
        assertThat(raw("{\"version\":1,\"items\":[{\"id\":\"abc\",\"text\":\"a\"}]}").getStatus())
                .isEqualTo(400);
        assertThat(raw("{\"version\":1,\"items\":[{\"id\":\"12\",\"text\":\"a\"}]}").getStatus())
                .isEqualTo(200);
    }

    @Test
    @DisplayName("방 구성원이 아니면 403, 없는 회의는 404")
    void nonMemberAndMissingMeeting() throws Exception {
        assertThat(patch(roomId, meetingId + 9999, 1, "A").getStatus()).isEqualTo(404);
        currentMember.clear();
        assertThat(patch(roomId, meetingId, 1, "A").getStatus()).isEqualTo(403);
    }

    private MockHttpServletResponse raw(String content) throws Exception {
        return mvc.perform(put("/api/v1/rooms/" + roomId + "/meetings/" + meetingId + "/agenda")
                .contentType(MediaType.APPLICATION_JSON).content(content)).andReturn().getResponse();
    }

    private MockHttpServletResponse patch(long room, long meeting, int version, String... texts) throws Exception {
        StringBuilder items = new StringBuilder();
        for (String text : texts) {
            items.append(items.isEmpty() ? "" : ",").append("{\"text\":\"").append(text).append("\"}");
        }
        return mvc.perform(put("/api/v1/rooms/" + room + "/meetings/" + meeting + "/agenda")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + version + ",\"items\":[" + items + "]}")).andReturn().getResponse();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> body(MockHttpServletResponse response) throws Exception {
        return json.readValue(response.getContentAsString(StandardCharsets.UTF_8), Map.class);
    }
}
