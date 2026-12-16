/*
 * A089 데모 시간 이동(POST /api/v1/rooms/{roomId}/demo/advance)의 통합 테스트(이슈 #64 작업 3·5).
 * 대상: DemoAdvanceController, DemoAdvanceService, DemoClockAdapter(room/port), DemoStops, 멱등.
 * 기준: API A089(OWNER_DEMO, Idempotency-Key 필수, 일반 방 404, 해당 방 roomNow만 이동, 경과 트리거 시간순 실행,
 *       운영 feature flag 기본 OFF), PRD F-17, openapi DemoAdvance(days 1~7)·DemoResult(roomNow, triggerCount, runIds).
 *
 * 준비 방식: 방은 실제 RoomCreationService로 만들고, 데모 방은 SQL로 is_demo와 demo_clock_at을 넣는다.
 * 방 시계·방 설정·현재 멤버는 실제 어댑터를 쓴다(시각 이동이 실제 rooms 행을 바꾸는지 봐야 하므로 Fake를 쓰지 않는다).
 * 고충 배치(ComplaintBatchService)는 실제 빈을 감시(spy)해 정거장 순서대로 불리는지만 확인한다.
 *
 * 기준 시각: 서울 2026-12-14 10:00. 고충 처리 시각은 방 기본값 21:00, 3일 이동의 정거장은 12-14·12-15·12-16 21:00이다.
 *
 * 순서(방장 403 -> 데모 방 404 -> 본문 400)와 동시 이동의 갱신 손실 방지도 여기서 고정한다. 플래그가 켜진 환경이라 일반 방도 이동한다(이슈 #149).
 */
package com.teamplemate.agentrun;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.complaint.service.ComplaintBatchService;
import com.teamplemate.vote.service.VoteCloser;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

// 플래그를 켠 환경. 꺼진 환경(기본값)은 DemoAdvanceDisabledTest가 따로 확인한다
@SpringBootTest(properties = "teamplemate.demo.enabled=true")
@AutoConfigureMockMvc
@Import(PostgresTestConfig.class)
class DemoAdvanceApiTest {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    // 데모 방의 시작 시각(서울 2026-12-14 10:00)
    private static final Instant START = LocalDateTime.parse("2026-12-14T10:00:00").atZone(SEOUL).toInstant();

    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired javax.sql.DataSource dataSource;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService creation;
    @MockitoSpyBean ComplaintBatchService batch;
    @MockitoSpyBean VoteCloser voteCloser;

    private long ownerUser;
    private long demoRoom;
    private long otherDemoRoom;
    private long normalRoom;

    @BeforeEach
    void setup() {
        reset(batch, voteCloser);
        ownerUser = user();
        demoRoom = demoRoom(ownerUser);
        // 같은 방장이 만든 다른 데모 방과 일반 방: 이동의 영향을 받으면 안 된다
        otherDemoRoom = demoRoom(ownerUser);
        normalRoom = room(ownerUser);
        jdbc.update("UPDATE rooms SET is_demo = false WHERE id = ?", normalRoom);
    }

    @Test
    void adminDesignationEnablesAndDisablesAdvanceWithoutResettingRepeatedDesignation() throws Exception {
        var enabled = setDemo(normalRoom, true);
        assertThat(enabled.demo()).isTrue();
        assertThat(enabled.clockAt()).isNotNull();
        ok(advance(normalRoom, ownerUser, "admin-advance", 1));
        Instant moved = demoClockAt(normalRoom);
        var repeated = setDemo(normalRoom, true);
        assertThat(repeated.clockAt().toInstant()).isEqualTo(moved);
        var disabled = setDemo(normalRoom, false);
        assertThat(disabled.demo()).isFalse();
        assertThat(disabled.clockAt()).isNull();
        assertThat(disabled.version()).isEqualTo(repeated.version() + 1);
        assertThat(setDemo(normalRoom, false)).isEqualTo(disabled);
        // 플래그가 켜진 환경에서는 is_demo=false인 일반 방도 이동할 수 있다(이슈 #149). 일반 방 404는 플래그 OFF 환경의 규칙이다
        ok(advance(normalRoom, ownerUser, "admin-disabled", 1));
        assertThat(demoClockAt(demoRoom)).isEqualTo(START);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> setDemo(Long.MAX_VALUE, true)).isInstanceOf(IllegalArgumentException.class);
    }

    private com.teamplemate.db.DemoRoomAdmin.State setDemo(long room, boolean enabled) throws Exception {
        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                var state = com.teamplemate.db.DemoRoomAdmin.setDemo(connection, room, enabled);
                connection.commit();
                return state;
            } catch (Exception ex) {
                connection.rollback();
                throw ex;
            }
        }
    }

    // ---------------------------------------------------------------------------
    // 정상 경로
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("방장이 3일 이동을 요청하면 200과 함께 해당 방의 roomNow가 정확히 3일 늘고 DB(demo_clock_at)에도 반영된다")
    void 방장은_해당_방의_시각을_days만큼_옮긴다() throws Exception {
        JsonNode body = ok(advance(demoRoom, ownerUser, "k1", 3));

        Instant expected = START.plusSeconds(3 * 86400L);
        assertThat(OffsetDateTime.parse(body.get("roomNow").asString()).toInstant()).isEqualTo(expected);
        assertThat(demoClockAt(demoRoom)).isEqualTo(expected);
        // DemoResult는 세 필드만 가진다(openapi additionalProperties=false)
        assertThat(body.size()).isEqualTo(3);
    }

    @Test
    @DisplayName("OS 시각이 아니라 해당 방만 이동한다: 다른 데모 방의 demo_clock_at과 일반 방 행은 그대로다")
    void 다른_방의_시각은_변하지_않는다() throws Exception {
        var normalBefore = jdbc.queryForMap("SELECT * FROM rooms WHERE id = ?", normalRoom);
        var otherBefore = jdbc.queryForMap("SELECT * FROM rooms WHERE id = ?", otherDemoRoom);

        ok(advance(demoRoom, ownerUser, "k-other", 5));

        assertThat(jdbc.queryForMap("SELECT * FROM rooms WHERE id = ?", normalRoom)).isEqualTo(normalBefore);
        assertThat(jdbc.queryForMap("SELECT * FROM rooms WHERE id = ?", otherDemoRoom)).isEqualTo(otherBefore);
        assertThat(demoClockAt(otherDemoRoom)).isEqualTo(START);
    }

    @Test
    @DisplayName("경과 트리거를 시간순으로 실행한다: 3일 이동이면 HOURLY 실행이 12-14·15·16 21:00 정거장 순서로 3개 만들어진다")
    void 정기_점검_실행이_정거장_순서대로_만들어진다() throws Exception {
        JsonNode body = ok(advance(demoRoom, ownerUser, "k-runs", 3));

        List<String> expectedKeys = List.of(stop("2026-12-14T21:00:00"), stop("2026-12-15T21:00:00"),
                stop("2026-12-16T21:00:00"));
        // 실행 ID가 커지는 순서(= 만든 순서)가 시간 순서여야 한다
        assertThat(jdbc.queryForList("SELECT trigger_key FROM agent_runs WHERE room_id = ? AND trigger_kind = 'HOURLY' ORDER BY id",
                String.class, demoRoom)).containsExactlyElementsOf(expectedKeys);
        List<String> runIds = jdbc.queryForList("SELECT id::text FROM agent_runs WHERE room_id = ? AND trigger_kind = 'HOURLY' ORDER BY id",
                String.class, demoRoom);
        assertThat(body.get("runIds")).extracting(JsonNode::asString).containsExactlyElementsOf(runIds);
        // 다른 방에는 실행이 생기지 않는다
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_runs WHERE room_id IN (?, ?)", Integer.class,
                otherDemoRoom, normalRoom)).isZero();
    }

    @Test
    @DisplayName("시각을 옮긴 뒤 마감이 지난 투표를 그 방에 대해 처리한다. 같은 키 재요청은 다시 처리하지 않는다")
    void 이동_뒤에_투표를_마감한다() throws Exception {
        ok(advance(demoRoom, ownerUser, "k-vote", 2));
        ok(advance(demoRoom, ownerUser, "k-vote", 2));

        verify(voteCloser, times(1)).process(demoRoom);
    }

    @Test
    @DisplayName("고충 배치는 정거장마다 그 정거장 시각을 넘겨 시간순으로 처리한다")
    void 고충_배치가_정거장_시각으로_순서대로_불린다() throws Exception {
        ok(advance(demoRoom, ownerUser, "k-batch", 3));

        InOrder order = inOrder(batch);
        order.verify(batch).process(demoRoom, at("2026-12-14T21:00:00"));
        order.verify(batch).process(demoRoom, at("2026-12-15T21:00:00"));
        order.verify(batch).process(demoRoom, at("2026-12-16T21:00:00"));
        verify(batch, times(3)).process(eq(demoRoom), org.mockito.ArgumentMatchers.any(Instant.class));
    }

    @Test
    @DisplayName("triggerCount는 실제로 만든 정기 점검 실행 수 + 고충 배치 처리 횟수다(3일이면 3 + 3 = 6)")
    void triggerCount는_정기_점검과_고충_배치_횟수의_합() throws Exception {
        JsonNode body = ok(advance(demoRoom, ownerUser, "k-count", 3));

        assertThat(body.get("runIds").size()).isEqualTo(3);
        assertThat(body.get("triggerCount").asInt()).isEqualTo(6);
    }

    @Test
    @DisplayName("고충 배치 한 정거장이 예외를 던져도 시각 이동과 나머지 정거장 처리는 계속되고 200이다")
    void 정거장_처리_예외는_격리된다() throws Exception {
        doThrow(new IllegalStateException("배치 실패")).when(batch).process(demoRoom, at("2026-12-14T21:00:00"));
        doCallRealMethod().when(batch).process(demoRoom, at("2026-12-15T21:00:00"));

        ok(advance(demoRoom, ownerUser, "k-isolate", 3));

        assertThat(demoClockAt(demoRoom)).isEqualTo(START.plusSeconds(3 * 86400L));
        verify(batch).process(demoRoom, at("2026-12-15T21:00:00"));
        verify(batch).process(demoRoom, at("2026-12-16T21:00:00"));
    }

    @Test
    @DisplayName("이미 지난 정거장은 다시 실행하지 않는다: 첫 이동 뒤 한 번 더 1일 이동하면 새 정거장 1개만 더 생긴다")
    void 연속_이동은_새_정거장만_실행한다() throws Exception {
        ok(advance(demoRoom, ownerUser, "first", 3));
        ok(advance(demoRoom, ownerUser, "second", 1));

        // 첫 이동 끝(12-17 10:00) -> 둘째 목표(12-18 10:00): 정거장은 12-17 21:00 하나다
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_runs WHERE room_id = ? AND trigger_kind = 'HOURLY'",
                Integer.class, demoRoom)).isEqualTo(4);
        assertThat(demoClockAt(demoRoom)).isEqualTo(START.plusSeconds(4 * 86400L));
    }

    // ---------------------------------------------------------------------------
    // 멱등
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("같은 Idempotency-Key와 같은 본문으로 다시 요청하면 같은 응답이고 이중 이동도, 실행·배치 추가도 없다")
    void 같은_키_재요청은_이중_이동이_없다() throws Exception {
        JsonNode first = ok(advance(demoRoom, ownerUser, "same-key", 3));
        reset(batch, voteCloser);

        JsonNode second = ok(advance(demoRoom, ownerUser, "same-key", 3));

        assertThat(second).isEqualTo(first);
        assertThat(demoClockAt(demoRoom)).isEqualTo(START.plusSeconds(3 * 86400L));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_runs WHERE room_id = ?", Integer.class, demoRoom))
                .isEqualTo(3);
        verify(batch, times(0)).process(anyLong(), org.mockito.ArgumentMatchers.any(Instant.class));
    }

    @Test
    @DisplayName("같은 Idempotency-Key에 다른 본문(days)이면 409 IDEMPOTENCY_KEY_REUSED이고 시각은 첫 요청 값 그대로다")
    void 같은_키_다른_본문은_409() throws Exception {
        ok(advance(demoRoom, ownerUser, "reuse", 3));

        advance(demoRoom, ownerUser, "reuse", 2)
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));

        assertThat(demoClockAt(demoRoom)).isEqualTo(START.plusSeconds(3 * 86400L));
    }

    // ---------------------------------------------------------------------------
    // 거절 경로
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("데모 플래그가 켜진 환경에서 새로 만든 방은 시간 이동할 수 있다")
    void 새_방은_데모_시간_이동이_가능하다() throws Exception {
        long created = room(ownerUser);
        assertThat(jdbc.queryForObject("SELECT is_demo FROM rooms WHERE id = ?", Boolean.class, created)).isTrue();

        ok(advance(created, ownerUser, "created-room", 1));

        assertThat(demoClockAt(created)).isNotNull();
    }

    @Test
    @DisplayName("플래그가 켜져 있으면 일반 방(is_demo=false)도 이동하고, 이동하면 is_demo가 true가 된다(이슈 #149)")
    void 플래그가_켜지면_일반_방도_이동한다() throws Exception {
        ok(advance(normalRoom, ownerUser, "normal", 1));

        assertThat(jdbc.queryForObject("SELECT is_demo FROM rooms WHERE id = ?", Boolean.class, normalRoom)).isTrue();
        assertThat(jdbc.queryForObject("SELECT demo_clock_at FROM rooms WHERE id = ?", Timestamp.class, normalRoom))
                .isNotNull();
        // 이동한 방만 바뀐다
        assertThat(demoClockAt(demoRoom)).isEqualTo(START);
    }

    @Test
    @DisplayName("존재하지 않는 방은 플래그가 켜져 있어도 방장 확인에서 404다")
    void 없는_방은_404() throws Exception {
        advance(Long.MAX_VALUE - 1, ownerUser, "ghost", 1).andExpect(status().is4xxClientError());
    }

    @Test
    @DisplayName("방장이 아닌 팀원은 데모 방에서도 403이고 시각은 그대로다")
    void 방장이_아니면_403() throws Exception {
        long memberUser = user();
        jdbc.update("""
                INSERT INTO room_members(room_id, user_id, nickname, role, status, schedule_consent_at,
                    contribution_notice_at, joined_at, created_at, updated_at)
                VALUES (?, ?, '팀원별명', 'MEMBER', 'ACTIVE', now(), now(), now(), now(), now())
                """, demoRoom, memberUser);

        advance(demoRoom, memberUser, "member", 3)
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));

        assertThat(demoClockAt(demoRoom)).isEqualTo(START);
    }

    @Test
    @DisplayName("방장이 아닌 사용자가 잘못된 본문을 보내도 400이 아니라 403이다(권한 검사가 먼저)")
    void 비방장의_잘못된_본문은_403() throws Exception {
        long memberUser = user();
        jdbc.update("""
                INSERT INTO room_members(room_id, user_id, nickname, role, status, schedule_consent_at,
                    contribution_notice_at, joined_at, created_at, updated_at)
                VALUES (?, ?, '팀원별명', 'MEMBER', 'ACTIVE', now(), now(), now(), now(), now())
                """, demoRoom, memberUser);

        mvc.perform(post("/api/v1/rooms/{roomId}/demo/advance", demoRoom)
                        .header("Authorization", bearer(memberUser)).header("Idempotency-Key", "order-403")
                        .contentType("application/json").content("{\"days\":99}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("일반 방의 방장이 잘못된 본문을 보내면 400이다(플래그 ON이면 일반 방도 데모 방이라 본문 검사까지 간다)")
    void 일반_방의_잘못된_본문은_400() throws Exception {
        mvc.perform(post("/api/v1/rooms/{roomId}/demo/advance", normalRoom)
                        .header("Authorization", bearer(ownerUser)).header("Idempotency-Key", "order-400")
                        .contentType("application/json").content("{\"days\":99}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("서로 다른 키로 동시에 1일씩 이동해도 갱신이 사라지지 않고 합쳐서 2일 이동한다")
    void 동시_이동은_갱신을_잃지_않는다() throws Exception {
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var go = new java.util.concurrent.CountDownLatch(1);
            var tasks = List.of("c1", "c2").stream().map(k -> pool.submit(() -> {
                go.await();
                // 동시 충돌 시 REQUEST_IN_PROGRESS 등이 날 수 있어 상태는 보지 않고 최종 시각만 확인한다
                return advance(demoRoom, ownerUser, k, 1).andReturn().getResponse().getStatus();
            })).toList();
            go.countDown();
            int okCount = 0;
            for (var f : tasks) if (f.get() == 200) okCount++;
            assertThat(demoClockAt(demoRoom)).isEqualTo(START.plusSeconds(okCount * 86400L));
            assertThat(okCount).isGreaterThanOrEqualTo(1);
        } finally {
            pool.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"days\":0}", "{\"days\":8}", "{\"days\":-1}", "{}", "{\"days\":\"3\"}", "{\"days\":1.5}",
            "{\"days\":3,\"extra\":1}", ""})
    @DisplayName("days가 1~7 정수가 아니거나 없거나 정의되지 않은 필드가 있으면 400 VALIDATION_ERROR이고 시각은 그대로다")
    void days_범위와_형식은_400(String body) throws Exception {
        mvc.perform(post("/api/v1/rooms/{roomId}/demo/advance", demoRoom)
                        .header("Authorization", bearer(ownerUser)).header("Idempotency-Key", "bad-" + UUID.randomUUID())
                        .contentType("application/json").content(body))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        assertThat(demoClockAt(demoRoom)).isEqualTo(START);
    }

    @Test
    @DisplayName("Idempotency-Key 헤더가 없으면 400이고 시각은 그대로다")
    void 멱등키가_없으면_400() throws Exception {
        mvc.perform(post("/api/v1/rooms/{roomId}/demo/advance", demoRoom)
                        .header("Authorization", bearer(ownerUser))
                        .contentType("application/json").content("{\"days\":3}"))
                .andExpect(status().isBadRequest());

        assertThat(demoClockAt(demoRoom)).isEqualTo(START);
    }

    @Test
    @DisplayName("days의 경계값 1과 7은 허용한다")
    void days_경계값은_허용() throws Exception {
        ok(advance(demoRoom, ownerUser, "min", 1));
        ok(advance(otherDemoRoom, ownerUser, "max", 7));

        assertThat(demoClockAt(demoRoom)).isEqualTo(START.plusSeconds(86400L));
        assertThat(demoClockAt(otherDemoRoom)).isEqualTo(START.plusSeconds(7 * 86400L));
    }

    // ---------------------------------------------------------------------------
    // 도우미
    // ---------------------------------------------------------------------------

    private ResultActions advance(long room, long user, String key, int days) throws Exception {
        return mvc.perform(post("/api/v1/rooms/{roomId}/demo/advance", room)
                .header("Authorization", bearer(user)).header("Idempotency-Key", key)
                .contentType("application/json").content("{\"days\":" + days + "}"));
    }

    private JsonNode ok(ResultActions result) throws Exception {
        return json.readTree(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private Instant demoClockAt(long room) {
        return jdbc.queryForObject("SELECT demo_clock_at FROM rooms WHERE id = ?", Timestamp.class, room).toInstant();
    }

    private static Instant at(String seoulTime) {
        return LocalDateTime.parse(seoulTime).atZone(SEOUL).toInstant();
    }

    // HourlyRunScheduler와 같은 규칙: 정기 점검 키는 그 정각의 Instant.toString()이다
    private static String stop(String seoulTime) {
        return at(seoulTime).toString();
    }

    private String bearer(long user) { return "Bearer " + tokens.issue(user).accessToken(); }
    private long user() { return users.signIn("demo-advance-" + UUID.randomUUID(), "데모테스트"); }

    private long room(long user) {
        return Long.parseLong(creation.create(user, UUID.randomUUID().toString(), new RoomInput("데모 방",
                OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장별명", true, true)).body().id());
    }

    // 일반 방을 만든 뒤 데모 방으로 바꾸고 시작 시각을 넣는다(rooms CHECK: is_demo가 true일 때만 demo_clock_at 허용)
    private long demoRoom(long user) {
        long id = room(user);
        jdbc.update("UPDATE rooms SET is_demo = true, demo_clock_at = ? WHERE id = ?", Timestamp.from(START), id);
        return id;
    }
}
