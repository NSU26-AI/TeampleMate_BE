/*
 * 회의 정리 작업 조회(GET /api/v1/jobs/{id})의 접근 권한과 응답을 고정한다(이슈 #109, A010).
 *
 * 기준: 회의 정리 작업은 그 방의 활성 멤버가 볼 수 있다. 남의 방, 나간(LEFT) 멤버는 존재 여부까지 숨겨 404(CLAUDE.md 6절).
 *       기존 시간표 작업은 요청자만 본다(이 규칙이 회의 작업 때문에 느슨해지면 안 된다).
 * 막으려는 잘못: 다른 방 사람이나 나간 팀원이 회의 작업을 보는 것, 시간표 작업이 방 멤버에게 열리는 것,
 *               회의 정리 실패에 "직접 입력" 안내가 뜨는 것(직접 입력은 시간표 전용).
 */
package com.teamplemate.job;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.job.entity.AsyncJob;
import com.teamplemate.job.repository.JobRepository;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.time.OffsetDateTime;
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

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Import(PostgresTestConfig.class)
class MeetingJobQueryTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService rooms;
    @Autowired JobRepository jobs;

    private long roomOwner;     // 방장(활성 멤버)
    private long member;        // 활성 멤버
    private long left;          // 나간 멤버
    private long outsider;      // 이 방과 무관한 사용자
    private long otherRoomUser; // 다른 방의 방장
    private long room;
    private long meetingJob;

    @BeforeEach
    void setup() {
        roomOwner = user("방장");
        member = user("활성");
        left = user("나간");
        outsider = user("외부");
        otherRoomUser = user("다른방");
        room = newRoom(roomOwner);
        newRoom(otherRoomUser);
        membership(room, member, "활성팀원", "ACTIVE");
        membership(room, left, "나간팀원", "LEFT");
        // 작업을 만든 사람은 방장이다. 조회하는 사람이 작업 주인이 아니어도 방 멤버면 볼 수 있어야 한다
        meetingJob = jobs.saveAndFlush(AsyncJob.meeting(roomOwner, room, 55)).getId();
    }

    @Test
    @DisplayName("같은 방 활성 멤버는 회의 작업을 200으로 조회하고 resourceType MEETING, 회의 ID, 단계가 보인다")
    void activeMemberSeesMeetingJob() throws Exception {
        jdbc.update("update jobs set status = 'RUNNING', stage = 'STT' where id = ?", meetingJob);

        // 작업 주인이 아닌 팀원
        fetch(meetingJob, member).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(Long.toString(meetingJob)))
                .andExpect(jsonPath("$.kind").value("MEETING_PROCESS"))
                .andExpect(jsonPath("$.status").value("RUNNING"))
                .andExpect(jsonPath("$.stage").value("STT"))
                .andExpect(jsonPath("$.resourceType").value("MEETING"))
                .andExpect(jsonPath("$.resourceId").value("55"))
                .andExpect(jsonPath("$.manualEntryAvailable").value(false));
        // 작업 주인(방장)
        fetch(meetingJob, roomOwner).andExpect(status().isOk()).andExpect(jsonPath("$.resourceType").value("MEETING"));
    }

    @Test
    @DisplayName("다른 방 사용자, 방과 무관한 사용자, LEFT 멤버는 회의 작업을 404로 못 본다")
    void nonMembersGetNotFound() throws Exception {
        for (long who : new long[] {otherRoomUser, outsider, left}) {
            fetch(meetingJob, who).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        }
    }

    @Test
    @DisplayName("작업을 만든 사람이라도 방에서 나갔으면(LEFT) 회의 작업을 못 본다")
    void leftJobOwnerGetsNotFound() throws Exception {
        long leftOwnedJob = jobs.saveAndFlush(AsyncJob.meeting(left, room, 56)).getId();

        fetch(leftOwnedJob, left).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("실패한 회의 작업은 공개 가능한 errorCode가 보이고 manualEntryAvailable은 false다")
    void failedMeetingJobHasNoManualEntry() throws Exception {
        jdbc.update("update jobs set status = 'FAILED', stage = 'EXTRACT', error_code = 'EXTRACTION_FAILED' where id = ?",
                meetingJob);

        fetch(meetingJob, member).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.errorCode").value("EXTRACTION_FAILED"))
                .andExpect(jsonPath("$.manualEntryAvailable").value(false));
    }

    @Test
    @DisplayName("회귀: 시간표 작업은 요청자만 보고, 같은 방 멤버를 포함한 다른 사람은 404다")
    void timetableJobStaysOwnerOnly() throws Exception {
        long timetableJob = jobs.saveAndFlush(AsyncJob.timetable(member, 42)).getId();

        fetch(timetableJob, member).andExpect(status().isOk())
                .andExpect(jsonPath("$.kind").value("TIMETABLE_PARSE"))
                .andExpect(jsonPath("$.resourceType").value("TIMETABLE"))
                .andExpect(jsonPath("$.resourceId").value("42"));
        // 같은 방 방장도, 무관한 사람도 볼 수 없다
        fetch(timetableJob, roomOwner).andExpect(status().isNotFound());
        fetch(timetableJob, outsider).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("회귀: 실패한 시간표 작업은 여전히 직접 입력(manualEntryAvailable=true)을 안내한다")
    void failedTimetableJobKeepsManualEntry() throws Exception {
        long timetableJob = jobs.saveAndFlush(AsyncJob.timetable(member, 42)).getId();
        jdbc.update("update jobs set status = 'FAILED', error_code = 'EXTRACTION_FAILED' where id = ?", timetableJob);

        fetch(timetableJob, member).andExpect(status().isOk()).andExpect(jsonPath("$.manualEntryAvailable").value(true));
    }

    // ---- 도우미 ----

    private ResultActions fetch(long jobId, long userId) throws Exception {
        return mvc.perform(get("/api/v1/jobs/" + jobId)
                .header("Authorization", "Bearer " + tokens.issue(userId).accessToken()));
    }

    private long user(String nickname) {
        return users.signIn("meeting-job-" + UUID.randomUUID(), nickname + "님");
    }

    private long newRoom(long ownerUser) {
        return Long.parseLong(rooms.create(ownerUser, UUID.randomUUID().toString(), new RoomInput("회의 작업 방",
                OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장별명", true, true)).body().id());
    }

    private void membership(long roomId, long userId, String nickname, String status) {
        jdbc.update("""
                INSERT INTO room_members(room_id,user_id,nickname,role,status,schedule_consent_at,
                  contribution_notice_at,joined_at,created_at,updated_at)
                VALUES (?, ?, ?, 'MEMBER', ?, now(), now(), now(), now(), now())
                """, roomId, userId, nickname, status);
    }
}
