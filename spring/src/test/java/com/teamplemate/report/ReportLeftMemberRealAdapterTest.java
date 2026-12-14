/*
 * 탈퇴(LEFT) 팀원이 실제 어댑터(CurrentMemberAdapter, ReportRoomAdapter, MemberDisplayNameAdapter)와 실제 JWT로
 * A082(조회)·A083(설명)·A084(확인)을 쓸 수 있는지 고정하는 통합 테스트(이슈 #68 최종 리뷰 Critical).
 *
 * 막으려는 문제: 서비스가 바깥 @Transactional 안에서 CurrentMemberPort.require의 FORBIDDEN을 잡아 삼키면,
 * 실제 어댑터는 자기 @Transactional(readOnly=true)에 참여하므로 전역 트랜잭션이 rollback-only가 되어
 * 커밋 때 UnexpectedRollbackException(500)이 난다. Fake 포트는 프록시가 없어 이를 재현하지 못하므로
 * 이 테스트는 BFakePortConfig를 쓰지 않고 실제 빈으로 확인한다.
 *
 * 준비: 방과 방장은 실제 RoomCreationService로 만들고, 다른 팀원은 SQL로 넣는다(DemoAdvanceApiTest 선례).
 * A081은 회의 어댑터가 503이라 쓰지 않고 스냅샷을 저장소로 직접 저장한다. 확인 대상은 방장과 탈퇴한 팀원 한 명이다.
 */
package com.teamplemate.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.report.entity.ReportSnapshot;
import com.teamplemate.report.repository.ReportSnapshotRepository;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestConfig.class)
class ReportLeftMemberRealAdapterTest {

    private static final String HASH = "a".repeat(64);

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService creation;
    @Autowired ReportSnapshotRepository snapshots;

    private long room;
    private long ownerMember;
    private long leftTargetUser;   // 확인 대상이었다가 탈퇴한 사람
    private long leftTargetMember;
    private long leftOtherUser;    // 확인 대상이 아닌 채 탈퇴한 사람
    private long strangerUser;     // 이 방 팀원이었던 적이 없는 사람
    private long reportId;

    @BeforeEach
    void setup() {
        long ownerUser = users.signIn("left-real-" + UUID.randomUUID(), "방장");
        room = Long.parseLong(creation.create(ownerUser, UUID.randomUUID().toString(), new RoomInput("리포트 방",
                OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장별명", true, true)).body().id());
        jdbc.update("UPDATE rooms SET phase = 'WRAP_UP' WHERE id = ?", room);
        ownerMember = jdbc.queryForObject("SELECT id FROM room_members WHERE room_id = ? AND user_id = ?",
                Long.class, room, ownerUser);

        leftTargetUser = users.signIn("left-real-" + UUID.randomUUID(), "탈퇴일");
        leftTargetMember = member(leftTargetUser, "탈퇴일별명");
        leftOtherUser = users.signIn("left-real-" + UUID.randomUUID(), "탈퇴이");
        member(leftOtherUser, "탈퇴이별명");
        strangerUser = users.signIn("left-real-" + UUID.randomUUID(), "외부인");

        // 두 사람이 확인 대상인 스냅샷을 만든 뒤 팀원 둘이 모두 탈퇴한다
        reportId = snapshots.save(ReportSnapshot.create(room, 1, snapshotBody(), HASH,
                List.of(ownerMember, leftTargetMember), Instant.parse("2026-12-14T12:00:00Z"))).getId();
        jdbc.update("UPDATE room_members SET status = 'LEFT' WHERE room_id = ? AND role = 'MEMBER'", room);
    }

    @Test
    @DisplayName("확인 대상이던 LEFT 팀원은 실제 어댑터에서도 조회(200)·설명(200)·확인(200, 저장됨)을 할 수 있다")
    void LEFT_대상은_조회_설명_확인이_된다() throws Exception {
        mvc.perform(get(url()).header("Authorization", bearer(leftTargetUser))).andExpect(status().isOk());

        mvc.perform(put(url() + "/my-explanation").header("Authorization", bearer(leftTargetUser))
                        .contentType("application/json")
                        .content("{\"contentHash\":\"" + HASH + "\",\"explanation\":\"탈퇴 전 설명\"}"))
                .andExpect(status().isOk());

        mvc.perform(put(url() + "/my-confirmation").header("Authorization", bearer(leftTargetUser))
                        .contentType("application/json").content("{\"contentHash\":\"" + HASH + "\"}"))
                .andExpect(status().isOk());

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM report_confirmations
                WHERE report_id = ? AND member_id = ? AND confirmed_at IS NOT NULL AND explanation = '탈퇴 전 설명'
                """, Integer.class, reportId, leftTargetMember)).isEqualTo(1);
    }

    @Test
    @DisplayName("확인 대상이 아닌 LEFT 사용자는 조회도 설명도 404로 존재를 숨긴다")
    void 대상이_아닌_LEFT는_404() throws Exception {
        mvc.perform(get(url()).header("Authorization", bearer(leftOtherUser)))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        mvc.perform(put(url() + "/my-confirmation").header("Authorization", bearer(leftOtherUser))
                        .contentType("application/json").content("{\"contentHash\":\"" + HASH + "\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("이 방 팀원이었던 적이 없는 사용자는 403이다")
    void 한_번도_팀원이_아니면_403() throws Exception {
        mvc.perform(get(url()).header("Authorization", bearer(strangerUser)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    @DisplayName("ACTIVE 방장도 실제 어댑터로 조회할 수 있다")
    void ACTIVE_방장은_조회된다() throws Exception {
        ResultActions result = mvc.perform(get(url()).header("Authorization", bearer(creatorUser())));
        result.andExpect(status().isOk());
    }

    private long creatorUser() {
        return jdbc.queryForObject("SELECT user_id FROM room_members WHERE id = ?", Long.class, ownerMember);
    }

    private String url() {
        return "/api/v1/rooms/" + room + "/reports/" + reportId;
    }

    private String bearer(long user) {
        return "Bearer " + tokens.issue(user).accessToken();
    }

    // 팀원 한 명을 ACTIVE로 넣고 room_members.id를 돌려준다(나중에 SQL로 LEFT로 바꾼다)
    private long member(long user, String nickname) {
        return jdbc.queryForObject("""
                INSERT INTO room_members(room_id, user_id, nickname, role, status, schedule_consent_at,
                    contribution_notice_at, joined_at, created_at, updated_at)
                VALUES (?, ?, ?, 'MEMBER', 'ACTIVE', now(), now(), now(), now(), now())
                RETURNING id
                """, Long.class, room, user, nickname);
    }

    // Assembler가 읽는 키만 가진 최소 스냅샷(집계 값은 비어 있다)
    private Map<String, Object> snapshotBody() {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("courseName", "소프트웨어공학");
        s.put("teamName", "리포트 방");
        s.put("periodStart", "2026-12-01");
        s.put("periodEnd", "2026-12-14");
        s.put("snapshotAt", "2026-12-14T12:00:00Z");
        s.put("members", List.of(memberBody(ownerMember), memberBody(leftTargetMember)));
        return s;
    }

    private static Map<String, Object> memberBody(long memberId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("memberId", memberId);
        for (String f : List.of("initialTaskIds", "receivedTaskIds", "completedOnTimeTaskIds",
                "completedLateTaskIds", "handedOverTaskIds", "evidenceEventIds")) {
            m.put(f, List.of());
        }
        m.put("attendedMeetings", 0);
        m.put("totalMeetings", 0);
        return m;
    }
}
