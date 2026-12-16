/*
 * ReportRoomPort의 실제 어댑터(ReportRoomAdapter)가 rooms, room_members를 읽는지 고정하는 통합 테스트.
 * 기준: 이슈 #68 Task 3, API 명세 A082 REPORT_SUBJECT(탈퇴한 본인도 자기 기록 대상이다), 1절(방 timezone).
 * 포트 인터페이스를 주입받고 BFakePortConfig는 가져오지 않는다. 실행 서버에서 실제로 선택되는 빈을 검증하기 위해서다.
 * 막으려는 것: 없는 방에 기본값을 답하는 일, 탈퇴한 팀원이 활성 목록(전원 확인 대상)에 남는 일,
 * 탈퇴한 본인이 자기 기록을 못 보는 일, 다른 방의 사용자가 이 방의 대상자로 잡히는 일, 로그인 없이 통과하는 일.
 * 방은 실제 생성 서비스로 만들고, 팀원 추가와 LEFT 전환은 SQL로 한다(참여·탈퇴 API가 아직 없다).
 */
package com.teamplemate.room.port;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.ReportRoomPort;
import com.teamplemate.user.service.UserService;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

@SpringBootTest
@Import(PostgresTestConfig.class)
class ReportRoomAdapterTest {

    @Autowired ReportRoomPort port;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired RoomCreationService creation;

    @BeforeEach
    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("room()은 방 이름, phase 문자열, 방 timezone을 돌려준다")
    void roomFacts() {
        long roomId = room("기여 확인 방", "America/New_York", users.signIn("r-" + UUID.randomUUID(), "방장"));
        jdbc.update("UPDATE rooms SET phase = 'IN_PROGRESS' WHERE id = ?", roomId);

        var facts = port.room(roomId);

        assertThat(facts.name()).isEqualTo("기여 확인 방");
        assertThat(facts.phase()).isEqualTo("IN_PROGRESS");
        assertThat(facts.zone()).isEqualTo(ZoneId.of("America/New_York"));
    }

    @Test
    @DisplayName("room()은 데모 방 여부(rooms.is_demo)를 demo로 돌려준다")
    void roomFactsDemo() {
        long roomId = room("데모 확인 방", "Asia/Seoul", users.signIn("r-" + UUID.randomUUID(), "방장"));
        jdbc.update("UPDATE rooms SET is_demo = false WHERE id = ?", roomId);
        assertThat(port.room(roomId).demo()).isFalse();

        jdbc.update("UPDATE rooms SET is_demo = true WHERE id = ?", roomId);

        assertThat(port.room(roomId).demo()).isTrue();
    }

    @Test
    @DisplayName("없는 방은 기본값 대신 RESOURCE_NOT_FOUND")
    void missingRoomIsNotFound() {
        assertThatThrownBy(() -> port.room(987_654_321L))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));
    }

    @Test
    @DisplayName("activeMemberIds는 ACTIVE 팀원만 돌려주고 LEFT와 다른 방 팀원은 제외한다")
    void activeMembersOnly() {
        long ownerUser = users.signIn("r-" + UUID.randomUUID(), "방장");
        long roomId = room("활성 확인", "Asia/Seoul", ownerUser);
        long ownerMember = memberIdOf(roomId, ownerUser);
        long active = member(roomId, users.signIn("r-" + UUID.randomUUID(), "활성"), "ACTIVE");
        member(roomId, users.signIn("r-" + UUID.randomUUID(), "탈퇴"), "LEFT");
        long otherRoom = room("다른 방", "Asia/Seoul", users.signIn("r-" + UUID.randomUUID(), "다른방장"));
        member(otherRoom, users.signIn("r-" + UUID.randomUUID(), "남"), "ACTIVE");

        List<Long> ids = port.activeMemberIds(roomId);

        assertThat(ids).containsExactlyInAnyOrder(ownerMember, active);
    }

    @Test
    @DisplayName("subjectMemberId는 로그인 사용자의 이 방 팀원 ID를 돌려준다")
    void subjectIsLoggedInMember() {
        long userId = users.signIn("r-" + UUID.randomUUID(), "방장");
        long roomId = room("대상자 확인", "Asia/Seoul", userId);
        authenticate(userId);

        assertThat(port.subjectMemberId(roomId)).contains(memberIdOf(roomId, userId));
    }

    @Test
    @DisplayName("subjectMemberId는 탈퇴(LEFT)한 본인도 찾는다")
    void leftMemberIsStillSubject() {
        long roomId = room("탈퇴 확인", "Asia/Seoul", users.signIn("r-" + UUID.randomUUID(), "방장"));
        long leftUser = users.signIn("r-" + UUID.randomUUID(), "탈퇴자");
        long leftMember = member(roomId, leftUser, "LEFT");
        authenticate(leftUser);

        assertThat(port.subjectMemberId(roomId)).contains(leftMember);
    }

    @Test
    @DisplayName("이 방의 팀원이었던 적 없는 사용자는 빈 값(다른 방 팀원이어도)")
    void nonMemberIsEmpty() {
        long roomId = room("외부인 확인", "Asia/Seoul", users.signIn("r-" + UUID.randomUUID(), "방장"));
        long otherOwner = users.signIn("r-" + UUID.randomUUID(), "다른방장");
        room("다른 방", "Asia/Seoul", otherOwner);
        authenticate(otherOwner);

        assertThat(port.subjectMemberId(roomId)).isEmpty();
    }

    @Test
    @DisplayName("로그인하지 않았으면 subjectMemberId는 UNAUTHENTICATED")
    void unauthenticatedIsRejected() {
        long roomId = room("미인증 확인", "Asia/Seoul", users.signIn("r-" + UUID.randomUUID(), "방장"));

        assertThatThrownBy(() -> port.subjectMemberId(roomId))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.UNAUTHENTICATED));
    }

    private long room(String name, String timezone, long ownerUserId) {
        return Long.parseLong(creation.create(ownerUserId, UUID.randomUUID().toString(),
                new RoomInput(name, OffsetDateTime.parse("2027-01-01T00:00:00Z"), timezone, "방장별명", true, true))
                .body().id());
    }

    /** 방장(생성 서비스가 만든 OWNER) 팀원 ID. */
    private long memberIdOf(long roomId, long userId) {
        return jdbc.queryForObject("SELECT id FROM room_members WHERE room_id = ? AND user_id = ?",
                Long.class, roomId, userId);
    }

    /** 팀원을 SQL로 넣는다. 만든 room_members.id를 돌려준다. */
    private long member(long roomId, long userId, String status) {
        return jdbc.queryForObject("""
                INSERT INTO room_members (room_id, user_id, nickname, role, status, schedule_consent_at,
                    contribution_notice_at, joined_at, created_at, updated_at)
                VALUES (?, ?, ?, 'MEMBER', ?, now(), now(), now(), now(), now())
                RETURNING id
                """, Long.class, roomId, userId, "별" + UUID.randomUUID().toString().substring(0, 6), status);
    }

    private static void authenticate(long userId) {
        Jwt jwt = Jwt.withTokenValue("test-access-token").header("alg", "HS256")
                .claim("token_use", "access").subject(String.valueOf(userId)).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt, List.of()));
    }
}
