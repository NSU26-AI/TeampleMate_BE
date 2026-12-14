/*
 * 방의 시각·설정·활성 여부를 rooms 테이블에서 읽는 서버 내부용 조회 서비스(이슈 #49).
 *
 * 누가 부르나: room/port의 어댑터(RoomClockAdapter, RoomSettingsAdapter, ActiveRoomAdapter)만 부른다.
 * 무엇을 부르나: rooms 테이블을 읽기만 한다. 아무것도 바꾸지 않는다.
 *
 * 주의: 컨트롤러에서 직접 쓰지 말 것. 로그인 사용자나 방 참여 여부를 확인하지 않으므로
 * 그대로 노출하면 남의 방 설정과 방 목록이 새어 나간다. 요청을 처리하는 쪽은 접근 확인을 거치는
 * RoomMemberService 등을 써야 한다. (스케줄러처럼 로그인 사용자가 없는 곳에서도 써야 해서 확인을 뺐다.)
 *
 * JPA 대신 JdbcClient를 쓰는 이유: 필요한 컬럼만 읽으면 되고, Room 엔티티와 RoomRepository를 고치지 않아도 된다.
 * JDBC 조회는 JPA의 미반영 변경을 자동으로 flush하지 않으므로, 같은 트랜잭션에서 방 값을 바꾼 뒤
 * 바로 읽어야 하는 쪽은 먼저 flush해야 한다.
 */
package com.teamplemate.room.service;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 방 설정과 활성 방 목록 조회(접근 확인 없음, 서버 내부 전용). */
@Service
public class RoomLookupService {

    /**
     * rooms에서 읽은 시각 관련 설정.
     *
     * @param timezone 방의 IANA timezone 이름
     * @param complaintBatchTime 모아 둔 고충을 처리하는 방 현지 시각
     * @param demo 시연용 방인지 여부
     * @param demoClockAt 시연용으로 옮겨 둔 방의 현재 시각. 옮긴 적이 없으면 null
     */
    public record RoomSettings(String timezone, LocalTime complaintBatchTime, boolean demo, Instant demoClockAt) { }

    private final JdbcClient jdbc;

    public RoomLookupService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @param roomId 방 ID
     * @return 방의 설정
     * @throws ApiException 방이 없으면 RESOURCE_NOT_FOUND. 기본값으로 답하지 않는 이유는 잘못된 방에 대해
     *         팔로업 일자나 마감 계산이 조용히 진행되면 안 되기 때문이다
     */
    @Transactional(readOnly = true)
    public RoomSettings settings(long roomId) {
        return jdbc.sql("SELECT timezone, complaint_batch_time, is_demo, demo_clock_at FROM rooms WHERE id = ?")
                .param(roomId)
                .query((rs, rowNum) -> {
                    // timestamptz는 OffsetDateTime으로 받아야 JVM 기본 timezone의 영향을 받지 않는다
                    OffsetDateTime demoClockAt = rs.getObject("demo_clock_at", OffsetDateTime.class);
                    return new RoomSettings(rs.getString("timezone"),
                            rs.getObject("complaint_batch_time", LocalTime.class),
                            rs.getBoolean("is_demo"),
                            demoClockAt == null ? null : demoClockAt.toInstant());
                })
                .optional()
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    /** @return 닫히지 않은(phase가 CLOSED가 아닌) 방 ID 목록. ID 오름차순이라 정기 점검 순서가 매번 같다 */
    @Transactional(readOnly = true)
    public List<Long> openRoomIds() {
        return jdbc.sql("SELECT id FROM rooms WHERE phase <> 'CLOSED' ORDER BY id")
                .query(Long.class)
                .list();
    }
}
