/* 회의 정리 테스트가 함께 쓰는 선행 데이터(녹음 파일 행, 동의 시각)를 SQL로 넣는다. */
package com.teamplemate.meeting;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

final class MeetingTestRows {

    private MeetingTestRows() {
    }

    /** 방 구성원의 사용자 ID. 파일 소유자와 작업 요청자 확인에 쓴다. */
    static long userIdOf(JdbcTemplate jdbc, long memberId) {
        return jdbc.queryForObject("select user_id from room_members where id = ?", Long.class, memberId);
    }

    /** files 행을 넣는다. roomId가 null이면 시간표 종류만 허용되므로(DB CHECK) 호출자가 맞춰 넘긴다. */
    static long file(JdbcTemplate jdbc, long ownerUserId, Long roomId, String kind) {
        return jdbc.queryForObject("insert into files (owner_user_id, room_id, kind, storage_key, original_name, "
                + "mime_type, size_bytes, state, created_at, updated_at) values (?, ?, ?, ?, 'a.m4a', 'audio/mp4', "
                + "10, 'UPLOADED', now(), now()) returning id", Long.class,
                ownerUserId, roomId, kind, "recordings/2026/" + UUID.randomUUID());
    }

    static void consent(JdbcTemplate jdbc, long meetingId, long memberId) {
        jdbc.update("update meeting_participants set recording_consent_at = now() "
                + "where meeting_id = ? and member_id = ?", meetingId, memberId);
    }
}
