/*
 * ReportRoomPort의 실제 어댑터. 기여 리포트가 필요한 방의 사실과 팀원 ID를 room 패키지 안에서 읽기 전용으로 조회한다.
 *
 * 누가 부르나: report 도메인의 서비스(포트를 통해서만).
 * 무엇을 읽나: rooms(이름, 단계, timezone), room_members(활성 목록, 로그인 사용자의 팀원 ID).
 * JdbcClient를 쓰는 이유: 필요한 컬럼만 읽으면 되고 A의 엔티티·Repository·서비스를 고치지 않아도 된다.
 */
package com.teamplemate.room.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.ReportRoomPort;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@Transactional(readOnly = true)
public class ReportRoomAdapter implements ReportRoomPort {

    private final JdbcClient jdbc;

    public ReportRoomAdapter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public RoomFacts room(long roomId) {
        // 없는 방에 기본값을 답하면 엉뚱한 시간대로 집계하게 되므로 404로 끝낸다
        return jdbc.sql("SELECT name, phase, timezone, is_demo FROM rooms WHERE id = :id")
                .param("id", roomId)
                .query((rs, n) -> new RoomFacts(rs.getString("name"), rs.getString("phase"),
                        ZoneId.of(rs.getString("timezone")), rs.getBoolean("is_demo")))
                .optional()
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    @Override
    public List<Long> activeMemberIds(long roomId) {
        // 탈퇴(LEFT) 팀원은 전원 확인 대상이 아니므로 ACTIVE만 읽는다
        return jdbc.sql("SELECT id FROM room_members WHERE room_id = :roomId AND status = 'ACTIVE' ORDER BY id")
                .param("roomId", roomId)
                .query(Long.class)
                .list();
    }

    @Override
    public Optional<Long> subjectMemberId(long roomId) {
        long userId = userId();
        // 탈퇴한 본인도 자기 기록의 대상이므로 상태를 거르지 않는다
        return jdbc.sql("SELECT id FROM room_members WHERE room_id = :roomId AND user_id = :userId ORDER BY id DESC LIMIT 1")
                .param("roomId", roomId)
                .param("userId", userId)
                .query(Long.class)
                .optional();
    }

    /** JWT subject에서 사용자 ID를 읽는다. CurrentMemberAdapter와 같은 규칙이며 실패하면 UNAUTHENTICATED. */
    private static long userId() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken jwt) || !jwt.isAuthenticated()) {
            throw new ApiException(ErrorCode.UNAUTHENTICATED);
        }
        String subject = jwt.getToken().getSubject();
        if (subject == null || !subject.matches("[1-9][0-9]*")) {
            throw new ApiException(ErrorCode.UNAUTHENTICATED);
        }
        try {
            return Long.parseLong(subject);
        } catch (NumberFormatException ex) {
            throw new ApiException(ErrorCode.UNAUTHENTICATED);
        }
    }
}
