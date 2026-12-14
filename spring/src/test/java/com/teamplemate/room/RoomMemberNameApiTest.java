package com.teamplemate.room;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.complaint.dto.ProposalKeyRequest;
import com.teamplemate.complaint.entity.ProposalReview;
import com.teamplemate.complaint.entity.ProposalSource;
import com.teamplemate.complaint.entity.RuleProposal;
import com.teamplemate.complaint.port.MemberNamePort;
import com.teamplemate.complaint.port.RuleVotePort;
import com.teamplemate.complaint.repository.ProposalReviewRepository;
import com.teamplemate.complaint.repository.RuleProposalRepository;
import com.teamplemate.complaint.service.RuleVoteService;
import com.teamplemate.conversation.port.MemberDisplayNamePort;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.OpenedVote;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestConfig.class)
class RoomMemberNameApiTest {
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService creation;
    @Autowired MemberNamePort memberNames;
    @Autowired MemberDisplayNamePort displayNames;
    @Autowired AgentRunService runs;
    @Autowired RuleProposalRepository proposals;
    @Autowired ProposalReviewRepository reviews;
    @Autowired RuleVoteService ruleVotes;
    @MockitoBean RuleVotePort votes;
    private long roomId;
    private long ownerUser;
    private long ownerMember;
    private long memberUser;
    private long memberId;

    @BeforeEach
    void setup() {
        ownerUser = user();
        roomId = room(ownerUser);
        ownerMember = jdbc.queryForObject("SELECT owner_member_id FROM rooms WHERE id = ?", Long.class, roomId);
        if (ownerMember == ownerUser) {
            roomId = room(ownerUser);
            ownerMember = jdbc.queryForObject("SELECT owner_member_id FROM rooms WHERE id = ?", Long.class, roomId);
        }
        memberUser = user();
        memberId = join(roomId, memberUser, "팀원별명", "ACTIVE");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void changesOnlyOwnRoomNicknameAndReturnsPublicMember(boolean owner) throws Exception {
        long user = owner ? ownerUser : memberUser;
        long id = owner ? ownerMember : memberId;
        long otherRoom = room(user);
        var before = row(id);
        var roomBefore = jdbc.queryForMap("SELECT * FROM rooms WHERE id = ?", roomId);
        jdbc.update("INSERT INTO user_skills(user_id, skill_key, created_at, updated_at) VALUES (?, 'SPRING', now(), now()), (?, 'FIGMA', now(), now())",
                user, user);
        var result = request(Long.toString(roomId), user, body("바꾼이름"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse();
        JsonNode response = json.readTree(result.getContentAsString());
        assertThat(response.size()).isEqualTo(5);
        if (owner) assertThat(id).isNotEqualTo(user);
        assertThat(response.get("id").isString()).isTrue();
        assertThat(response.get("id").asString()).isEqualTo(Long.toString(id));
        assertThat(response.get("nickname").asString()).isEqualTo("바꾼이름");
        assertThat(response.get("role").asString()).isEqualTo(owner ? "OWNER" : "MEMBER");
        assertThat(response.get("status").asString()).isEqualTo("ACTIVE");
        assertThat(response.get("skills").toString()).isEqualTo("[\"FIGMA\",\"SPRING\"]");
        var after = row(id);
        assertThat(after.get("nickname")).isEqualTo("바꾼이름");
        before.remove("nickname"); before.remove("updated_at");
        after.remove("nickname"); after.remove("updated_at");
        assertThat(after).isEqualTo(before);
        assertThat(jdbc.queryForMap("SELECT * FROM rooms WHERE id = ?", roomId)).isEqualTo(roomBefore);
        assertThat(users.profile(user).nickname()).isEqualTo("전역이름");
        assertThat(jdbc.queryForObject("SELECT nickname FROM room_members WHERE room_id = ? AND user_id = ?",
                String.class, otherRoom, user)).isEqualTo("방장별명");
        assertThat(row(owner ? memberId : ownerMember).get("nickname")).isEqualTo(owner ? "팀원별명" : "방장별명");
        mvc.perform(get("/api/v1/rooms/{roomId}/members", roomId)
                        .header("Authorization", "Bearer " + tokens.issue(user).accessToken()))
                .andExpect(status().isOk()).andExpect(jsonPath("$[?(@.id == '" + id + "')].nickname").value("바꾼이름"));
        assertThat(memberNames.findAllNames(roomId)).contains("바꾼이름");
        assertThat(displayNames.find(roomId, id)).contains("바꾼이름");
    }

    @Test
    void sameNameCanBeRetriedWithoutChangingTimestampAndSkillsCanBeEmpty() throws Exception {
        var before = row(memberId);
        for (int i = 0; i < 2; i++) {
            request(Long.toString(roomId), memberUser, body("팀원별명"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.skills").isEmpty());
        }
        assertThat(row(memberId)).isEqualTo(before);
    }

    @Test
    void sameNicknameIsAllowedInAnotherRoom() throws Exception {
        long otherRoom = room(user());
        join(otherRoom, user(), "공통이름", "ACTIVE");
        request(Long.toString(roomId), memberUser, body("공통이름")).andExpect(status().isOk());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "LEFT", "WITHDRAWN"})
    void allExistingMembersReserveTheirNickname(String state) throws Exception {
        long user = user();
        join(roomId, user, "이미쓴이름", state.equals("LEFT") ? "LEFT" : "ACTIVE");
        if (state.equals("WITHDRAWN")) jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", user);
        var before = row(memberId);
        error(request(Long.toString(roomId), memberUser, body("이미쓴이름")), 409, "NICKNAME_TAKEN");
        assertThat(row(memberId)).isEqualTo(before);
    }

    @Test
    void concurrentMembersCompetingForSameNicknameHaveOneWinner() throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Callable<Integer> owner = () -> {
                barrier.await(10, TimeUnit.SECONDS);
                return concurrentRename(ownerUser);
            };
            Callable<Integer> member = () -> {
                barrier.await(10, TimeUnit.SECONDS);
                return concurrentRename(memberUser);
            };
            var a = executor.submit(owner);
            var b = executor.submit(member);
            assertThat(List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_members WHERE room_id = ? AND nickname = '동시이름'",
                Integer.class, roomId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_members WHERE room_id = ? AND nickname IN ('방장별명','팀원별명')",
                Integer.class, roomId)).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"회의", "반대"})
    void pendingRulesRecheckChangedNameInTextAndOptionsBeforePublishing(String nickname) throws Exception {
        jdbc.update("UPDATE rooms SET is_demo = true, demo_clock_at = '2027-01-02T13:00:00Z' WHERE id = ?", roomId);
        long run = runs.start(roomId, TriggerType.HOURLY, UUID.randomUUID().toString());
        RuleProposal proposal = RuleProposal.draft(roomId, ProposalSource.DATA_PATTERN, null, run,
                "회의 시간을 함께 정해요", List.of("찬성", "반대"), "{}");
        proposal.markPassed(Instant.parse("2027-01-02T00:00:00Z"));
        proposal = proposals.saveAndFlush(proposal);
        reviews.saveAndFlush(ProposalReview.record(proposal, 0, true, List.of(), UUID.randomUUID().toString()));
        var key = new ProposalKeyRequest(Long.toString(roomId), Long.toString(run), proposal.getId().toString(),
                proposal.getVersion(), proposal.getContentHash(), null);
        request(Long.toString(roomId), memberUser, body(nickname)).andExpect(status().isOk());
        assertThatThrownBy(() -> ruleVotes.publish(key)).isInstanceOfSatisfying(ApiException.class,
                ex -> assertThat(ex.code()).isEqualTo(ErrorCode.VALIDATION_ERROR));
        verifyNoInteractions(votes);
        assertThat(jdbc.queryForObject("SELECT status FROM rule_proposals WHERE id = ?", String.class, proposal.getId()))
                .isEqualTo("REVIEW_PASSED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM messages WHERE room_id = ?", Integer.class, roomId)).isZero();
        request(Long.toString(roomId), memberUser, body("다른이름")).andExpect(status().isOk());
        when(votes.open(anyLong(), anyLong(), anyString(), anyList(), any())).thenAnswer(i ->
                new OpenedVote(i.getArgument(1), "OPEN", i.getArgument(4), List.of(
                        new OpenedVote.OpenedOption(1, "찬성", "ADOPT_RULE"),
                        new OpenedVote.OpenedOption(2, "반대", "ADOPT_RULE"))));
        ruleVotes.publish(key);
        verify(votes).open(eq(roomId), eq(proposal.getId()), anyString(), anyList(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"nickname\":null}", "{\"nickname\":\"\"}", "{\"nickname\":\"  \"}",
            "{\"nickname\":\"가\"}", "{\"nickname\":\"가나다라마바사아자차카\"}",
            "{\"nickname\":\"가\\n나\"}", "{\"nickname\":123}", "{\"nickname\":true}",
            "{\"nickname\":[]}", "{\"nickname\":{}}", "{\"nickname\":\"새이름\",\"memberId\":\"1\"}",
            "{\"nickname\":\"새이름\",\"role\":\"OWNER\"}", "null", "[]", "{", ""})
    void invalidBodyDoesNotChangeStoredMember(String body) throws Exception {
        var before = row(memberId);
        error(request(Long.toString(roomId), memberUser, body), 400, "VALIDATION_ERROR");
        assertThat(row(memberId)).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"두자", "가나다라마바사아자차", "😀😀", "😀😀😀😀😀😀😀😀😀😀"})
    void unicodeCodePointLengthBoundariesAreAccepted(String nickname) throws Exception {
        request(Long.toString(roomId), memberUser, body(nickname)).andExpect(status().isOk())
                .andExpect(jsonPath("$.nickname").value(nickname));
        assertThat(row(memberId).get("nickname")).isEqualTo(nickname);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "01", "+1", "abc", "1.5", " ", "9223372036854775808"})
    void invalidRoomIdUsesCommon400(String id) throws Exception {
        error(request(id, memberUser, body("새이름")), 400, "VALIDATION_ERROR");
    }

    @ParameterizedTest
    @ValueSource(strings = {"outsider", "left", "withdrawn", "missing-user", "other-room-owner", "missing-room"})
    void onlyActiveUserAndActiveMembershipCanRename(String scenario) throws Exception {
        long user = memberUser;
        long room = roomId;
        int status = 403;
        String code = "FORBIDDEN";
        switch (scenario) {
            case "outsider" -> user = user();
            case "left" -> jdbc.update("UPDATE room_members SET status = 'LEFT' WHERE id = ?", memberId);
            case "withdrawn" -> {
                jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", user);
                status = 401; code = "UNAUTHENTICATED";
            }
            case "missing-user" -> { user = Long.MAX_VALUE; status = 401; code = "UNAUTHENTICATED"; }
            case "other-room-owner" -> { user = user(); room(user); }
            case "missing-room" -> room = Long.MAX_VALUE;
            default -> throw new AssertionError(scenario);
        }
        var before = row(memberId);
        error(request(Long.toString(room), user, body("새이름")), status, code);
        assertThat(row(memberId)).isEqualTo(before);
    }

    @Test
    void identitySpoofingCannotRenameAnotherMemberAndJsonIsRequired() throws Exception {
        String path = "/api/v1/rooms/" + roomId + "/members/me";
        error(mvc.perform(patch(path).header("X-User-Id", memberUser).contentType("application/json").content(body("새이름"))),
                401, "UNAUTHENTICATED");
        error(mvc.perform(patch(path).header("Authorization", "Bearer invalid").contentType("application/json").content(body("새이름"))),
                401, "UNAUTHENTICATED");
        error(mvc.perform(patch(path).header("Authorization", "Bearer " + tokens.issue(user()).accessToken())
                .header("X-User-Id", memberUser).param("userId", Long.toString(memberUser))
                .contentType("application/json").content(body("새이름"))), 403, "FORBIDDEN");
        mvc.perform(patch(path).header("Authorization", "Bearer " + tokens.issue(memberUser).accessToken())
                .header("X-User-Id", ownerUser).param("memberId", Long.toString(ownerMember))
                .contentType("application/json").content(body("새이름"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(Long.toString(memberId)));
        assertThat(row(ownerMember).get("nickname")).isEqualTo("방장별명");
        error(mvc.perform(patch(path).header("Authorization", "Bearer " + tokens.issue(memberUser).accessToken())
                .contentType("text/plain").content(body("새이름"))), 415, "VALIDATION_ERROR");
    }

    private int concurrentRename(long user) throws Exception {
        var result = request(Long.toString(roomId), user, body("동시이름"));
        int status = result.andReturn().getResponse().getStatus();
        if (status == 409) error(result, 409, "NICKNAME_TAKEN");
        return status;
    }

    private String body(String nickname) { return json.writeValueAsString(Map.of("nickname", nickname)); }
    private Map<String, Object> row(long id) { return jdbc.queryForMap("SELECT * FROM room_members WHERE id = ?", id); }
    private long user() { return users.signIn("room-name-" + UUID.randomUUID(), "전역이름"); }
    private long room(long user) {
        return Long.parseLong(creation.create(user, UUID.randomUUID().toString(), new RoomInput("별명 변경 방",
                OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장별명", true, true)).body().id());
    }
    private long join(long room, long user, String nickname, String status) {
        return jdbc.queryForObject("""
                INSERT INTO room_members(room_id, user_id, nickname, role, status, schedule_consent_at,
                    contribution_notice_at, joined_at, created_at, updated_at)
                VALUES (?, ?, ?, 'MEMBER', ?, now(), now(), now(), now(), now()) RETURNING id
                """, Long.class, room, user, nickname, status);
    }
    private ResultActions request(String room, long user, String body) throws Exception {
        return mvc.perform(patch("/api/v1/rooms/{roomId}/members/me", room)
                .header("Authorization", "Bearer " + tokens.issue(user).accessToken())
                .contentType("application/json").content(body));
    }
    private void error(ResultActions result, int status, String code) throws Exception {
        var response = result.andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.fieldErrors").isArray()).andReturn().getResponse();
        JsonNode body = json.readTree(response.getContentAsString());
        assertThat(body.size()).isEqualTo(4);
        assertThat(body.get("requestId").asString()).isNotBlank().isEqualTo(response.getHeader("X-Request-Id"));
    }
}
