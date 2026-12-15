/*
 * 녹음 정리 파이프라인 검증(변환, 전사, 추출, 저장). 막으려는 잘못:
 *  - 단계 표시가 빠지거나 순서가 바뀌는 것(폴링하는 화면이 진행 상황을 못 봄)
 *  - 결정의 근거 발언 번호가 DB id로 바뀌지 않거나, 범위 밖 번호가 그대로 저장되는 것
 *  - 일부 단계가 실패했는데 회의록이 반쯤 남거나 회의가 PROCESSING에 갇히는 것
 *  - 전사 원문과 presigned URL이 로그나 오류 코드에 새는 것
 * 파이프라인은 비동기 진입점(run)이 아니라 같은 스레드에서 도는 execute로 호출해 결과를 바로 확인한다.
 */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.file.TestObjectStorage;
import com.teamplemate.meeting.port.FakeAiMeetingClient;
import com.teamplemate.meeting.port.FakeMeetingJobPort;
import com.teamplemate.meeting.service.MeetingCreationService;
import com.teamplemate.meeting.service.RecordingPipeline;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.complaint.port.FakeMemberNamePort;
import com.teamplemate.vote.VoteRows;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class, TestObjectStorage.Config.class})
class RecordingPipelineTest {

    private static final Instant STARTS = Instant.parse("2026-12-16T01:00:00Z");
    private static final Instant ENDS = Instant.parse("2026-12-16T02:00:00Z");

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private MeetingCreationService creation;
    @Autowired
    private RecordingPipeline pipeline;
    @Autowired
    private com.teamplemate.meeting.service.MinutesDraftWriter writer;
    @Autowired
    private FakeMeetingJobPort jobs;
    @Autowired
    private FakeAiMeetingClient ai;
    @Autowired
    private FakeRoomClockPort clock;
    @Autowired
    private FakeMemberNamePort names;

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private long roomId;
    private long ownerMember;
    private long meetingId;
    private long fileId;
    private long jobId;

    @BeforeEach
    void seed() {
        VoteRows.clear(jdbc);
        clock.clear();
        jobs.clear();
        ai.clear();
        names.clear();
        roomId = VoteRows.room(jdbc);
        long owner = VoteRows.owner(jdbc, roomId);
        ownerMember = owner;
        meetingId = creation.createScheduled(roomId, STARTS, ENDS, List.of(owner));
        fileId = MeetingTestRows.file(jdbc, MeetingTestRows.userIdOf(jdbc, owner), roomId, "RECORDING");
        clock.setRoomNow(roomId, ENDS.plusSeconds(60));
        names.setNames(roomId, List.of("방장", "나영"));
        // 서비스가 시작한 뒤의 상태를 그대로 만든다: 회의는 PROCESSING, 작업은 QUEUED
        jdbc.update("update meetings set status = 'PROCESSING', recording_file_id = ? where id = ?", fileId, meetingId);
        jobId = jobs.create(1L, roomId, meetingId);
        logs.start();
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).addAppender(logs);
    }

    @AfterEach
    void detach() {
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).detachAppender(logs);
    }

    @Test
    @DisplayName("성공하면 단계가 CONVERT, STT, EXTRACT, ASSIGN 순으로 기록되고 작업이 SUCCEEDED가 된다")
    void recordsStagesInOrder() {
        pipeline.execute(jobId, meetingId, roomId, fileId);

        FakeMeetingJobPort.Job job = jobs.job(jobId);
        assertThat(job.stages).containsExactly("CONVERT", "STT", "EXTRACT", "ASSIGN");
        assertThat(job.status).isEqualTo("SUCCEEDED");
        assertThat(job.errorCode).isNull();
        // 전사는 5분짜리 presigned URL로 받는다(원본 비공개 버킷, CLAUDE.md 8절)
        assertThat(ai.transcribeUrls).hasSize(1).allMatch(u -> u.contains("X-Amz-Expires=300"));
        // 추출 요청에는 방 구성원 표시 이름이 들어간다
        assertThat(ai.extractNicknames).containsExactly(List.of("방장", "나영"));
    }

    @Test
    @DisplayName("화자, 발언, 결정, 회의록 초안이 저장되고 회의가 COMPLETED가 된다")
    void savesDraftAndCompletesMeeting() {
        pipeline.execute(jobId, meetingId, roomId, fileId);

        List<Map<String, Object>> speakers = jdbc.queryForList(
                "select speaker_key, member_id, mapping_source from meeting_speakers where meeting_id = ? order by speaker_key",
                meetingId);
        assertThat(speakers).extracting(r -> r.get("speaker_key")).containsExactly("SPEAKER_00", "SPEAKER_01");
        assertThat(speakers).allSatisfy(r -> {
            assertThat(r.get("member_id")).isNull();
            assertThat(r.get("mapping_source")).isEqualTo("UNMAPPED");
        });

        List<Map<String, Object>> utterances = jdbc.queryForList(
                "select u.sequence, u.start_ms, u.end_ms, u.text, s.speaker_key from utterances u "
                        + "join meeting_speakers s on s.id = u.speaker_id where u.meeting_id = ? order by u.sequence", meetingId);
        assertThat(utterances).extracting(r -> r.get("sequence")).containsExactly(1, 2, 3);
        assertThat(utterances).extracting(r -> r.get("speaker_key")).containsExactly("SPEAKER_00", "SPEAKER_01", "SPEAKER_00");
        assertThat(utterances.getFirst().get("text")).isEqualTo(FakeAiMeetingClient.SECRET_TEXT);

        Map<String, Object> minutes = jdbc.queryForMap(
                "select summary, state, version, task_candidates::text as candidates from meeting_minutes where meeting_id = ?", meetingId);
        assertThat(minutes.get("summary")).isEqualTo("회의 요약");
        assertThat(minutes.get("state")).isEqualTo("DRAFT");
        assertThat(minutes.get("version")).isEqualTo(1);
        List<Map<String, Object>> candidates = new JsonMapper().readValue((String) minutes.get("candidates"), List.class);
        assertThat(candidates).hasSize(1);
        Map<String, Object> c = candidates.getFirst();
        assertThat(c).containsEntry("candidateKey", "c1").containsEntry("title", "발표 자료 만들기")
                .containsEntry("description", "").containsEntry("dueAt", "2026-12-20")
                .containsEntry("estimatedMinutes", 120)
                .containsEntry("requiredSkills", List.of("ppt")).containsEntry("stepTexts", List.of("초안", "검토"))
                .containsEntry("rubricItemIds", List.of());
        // 화자와 멤버의 연결은 A053 뒤라 null, 기존 업무 연결도 아직 없다
        assertThat(c).containsKeys("existingTaskId", "volunteerMemberId");
        assertThat(c.get("existingTaskId")).isNull();
        assertThat(c.get("volunteerMemberId")).isNull();

        Map<String, Object> meeting = jdbc.queryForMap("select status, processed_at from meetings where id = ?", meetingId);
        assertThat(meeting.get("status")).isEqualTo("COMPLETED");
        assertThat(meeting.get("processed_at")).isNotNull();
    }

    @Test
    @DisplayName("결정의 근거 발언 번호는 DB id로 바뀌고 범위 밖 번호는 버려진다")
    void convertsAndFiltersSourceIndexes() {
        pipeline.execute(jobId, meetingId, roomId, fileId);

        List<Long> ids = jdbc.queryForList("select id from utterances where meeting_id = ? order by sequence",
                Long.class, meetingId);
        List<Map<String, Object>> decisions = jdbc.queryForList(
                "select text, status, confirmed, source_utterance_ids::text as ids from decisions "
                        + "where meeting_id = ? order by id", meetingId);

        assertThat(decisions).hasSize(2);
        assertThat(decisions.get(0).get("status")).isEqualTo("DECIDED");
        assertThat(decisions.get(0).get("confirmed")).isEqualTo(false);
        // 인덱스 [0, 2] -> 첫째와 셋째 발언의 id
        assertThat(decisions.get(0).get("ids")).isEqualTo("[" + ids.get(0) + ", " + ids.get(2) + "]");
        // 인덱스 [1, 99, -1] -> 범위 밖 99와 -1은 버리고 둘째 발언의 id만
        assertThat(decisions.get(1).get("status")).isEqualTo("DEFERRED");
        assertThat(decisions.get(1).get("ids")).isEqualTo("[" + ids.get(1) + "]");
    }

    @Test
    @DisplayName("전사가 실패하면 작업은 FAILED와 공개 오류 코드, 회의록은 없고 회의는 SCHEDULED로 돌아간다")
    void transcribeFailureRollsBack() {
        ai.failTranscribe(new IllegalStateException("원문 " + FakeAiMeetingClient.SECRET_TEXT));

        pipeline.execute(jobId, meetingId, roomId, fileId);

        assertFailedAndReverted();
        assertThat(jobs.job(jobId).stages).containsExactly("CONVERT", "STT");
    }

    @Test
    @DisplayName("추출이 실패해도 같다. 이미 전사한 발언도 저장하지 않는다")
    void extractFailureRollsBack() {
        ai.failExtract(new IllegalStateException("원문 " + FakeAiMeetingClient.SECRET_TEXT));

        pipeline.execute(jobId, meetingId, roomId, fileId);

        assertFailedAndReverted();
        assertThat(jobs.job(jobId).stages).containsExactly("CONVERT", "STT", "EXTRACT");
        assertThat(jdbc.queryForObject("select count(*) from utterances where meeting_id = ?", Integer.class, meetingId))
                .isZero();
    }

    @Test
    @DisplayName("이미 회의록이 있으면 덮어쓰지 않고 INVALID_STATE로 실패 처리한다")
    void existingMinutesAreNotOverwritten() {
        jdbc.update("insert into meeting_minutes (meeting_id, summary, task_candidates, state, version, created_at, "
                + "updated_at) values (?, '기존', '[]'::jsonb, 'DRAFT', 3, now(), now())", meetingId);

        pipeline.execute(jobId, meetingId, roomId, fileId);

        assertThat(jobs.job(jobId).status).isEqualTo("FAILED");
        assertThat(jobs.job(jobId).errorCode).isEqualTo("INVALID_STATE");
        assertThat(jdbc.queryForObject("select summary from meeting_minutes where meeting_id = ?", String.class, meetingId))
                .isEqualTo("기존");
        assertThat(jdbc.queryForObject("select status from meetings where id = ?", String.class, meetingId))
                .isEqualTo("SCHEDULED");
    }

    @Test
    @DisplayName("로그와 오류 코드에 전사 원문과 presigned URL이 남지 않는다")
    void doesNotLeakTranscriptOrUrl() {
        ai.failExtract(new IllegalStateException("원문 " + FakeAiMeetingClient.SECRET_TEXT + " " + "X-Amz-Signature=abc"));

        pipeline.execute(jobId, meetingId, roomId, fileId);

        String allLogs = logs.list.stream().map(ILoggingEvent::getFormattedMessage).reduce("", (a, b) -> a + "\n" + b)
                + logs.list.stream().map(e -> String.valueOf(e.getThrowableProxy())).reduce("", (a, b) -> a + b);
        assertThat(allLogs).doesNotContain(FakeAiMeetingClient.SECRET_TEXT).doesNotContain("X-Amz-")
                .doesNotContain("test-storage.invalid");
        assertThat(jobs.job(jobId).errorCode).doesNotContain(FakeAiMeetingClient.SECRET_TEXT);
    }

    @Test
    @DisplayName("발언이 0개인 전사는 성공이 아니라 NO_VALID_CONTENT 실패이고, 회의는 SCHEDULED로 돌아가며 회의록이 없다")
    void emptyTranscriptFails() {
        ai.setTranscript(new com.teamplemate.meeting.port.Transcript("fake", List.of(), List.of()));

        pipeline.execute(jobId, meetingId, roomId, fileId);

        assertThat(jobs.job(jobId).status).isEqualTo("FAILED");
        assertThat(jobs.job(jobId).errorCode).isEqualTo("NO_VALID_CONTENT");
        // 빈 전사로는 추출을 부르지 않는다
        assertThat(ai.extractNicknames).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from meeting_minutes where meeting_id = ?", Integer.class,
                meetingId)).isZero();
        assertThat(jdbc.queryForObject("select status from meetings where id = ?", String.class, meetingId))
                .isEqualTo("SCHEDULED");
    }

    @Test
    @DisplayName("정리기가 이미 회의를 SCHEDULED로 되돌린 뒤 늦게 실행된 파이프라인은 AI를 부르지 않고 회의록을 쓰지 않으며 작업만 INVALID_STATE로 닫는다")
    void lateRunAfterRevertDoesNothing() {
        jdbc.update("update meetings set status = 'SCHEDULED' where id = ?", meetingId);

        pipeline.execute(jobId, meetingId, roomId, fileId);

        assertThat(jobs.job(jobId).status).isEqualTo("FAILED");
        assertThat(jobs.job(jobId).errorCode).isEqualTo("INVALID_STATE");
        assertThat(ai.transcribeUrls).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from meeting_minutes where meeting_id = ?", Integer.class,
                meetingId)).isZero();
        assertThat(jdbc.queryForObject("select status from meetings where id = ?", String.class, meetingId))
                .isEqualTo("SCHEDULED");
    }

    @Test
    @DisplayName("다른 녹음으로 새 정리가 시작된 회의(PROCESSING, 다른 파일)는 옛 파이프라인이 건드리지 않고, 새 작업의 PROCESSING도 되돌리지 않는다")
    void staleRunDoesNotTouchNewerRun() {
        long otherFile = MeetingTestRows.file(jdbc, MeetingTestRows.userIdOf(jdbc, ownerMember), roomId, "RECORDING");
        jdbc.update("update meetings set recording_file_id = ? where id = ?", otherFile, meetingId);

        pipeline.execute(jobId, meetingId, roomId, fileId);

        assertThat(jobs.job(jobId).errorCode).isEqualTo("INVALID_STATE");
        assertThat(ai.transcribeUrls).isEmpty();
        assertThat(jdbc.queryForObject("select status from meetings where id = ?", String.class, meetingId))
                .isEqualTo("PROCESSING");
    }

    @Test
    @DisplayName("저장 단계(write)도 PROCESSING·같은 녹음이 아니면 INVALID_STATE로 거절하고 아무것도 쓰지 않으며, 실패 복구(revert)는 다른 녹음의 PROCESSING을 되돌리지 않는다")
    void writerAndRevertCheckRecordingFile() {
        long otherFile = fileId + 999;
        var transcript = ai.transcribe("u");
        var extracted = ai.extract(transcript.utterances(), List.of());

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> writer.write(meetingId, roomId, otherFile, transcript, extracted))
                .isInstanceOf(com.teamplemate.shared.error.ApiException.class);
        writer.revert(meetingId, otherFile);

        assertThat(jdbc.queryForObject("select count(*) from meeting_minutes where meeting_id = ?", Integer.class,
                meetingId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from utterances where meeting_id = ?", Integer.class,
                meetingId)).isZero();
        assertThat(jdbc.queryForObject("select status from meetings where id = ?", String.class, meetingId))
                .isEqualTo("PROCESSING");
        // 같은 녹음이면 되돌린다
        writer.revert(meetingId, fileId);
        assertThat(jdbc.queryForObject("select status from meetings where id = ?", String.class, meetingId))
                .isEqualTo("SCHEDULED");
    }

    @Test
    @DisplayName("AI 호출이 명세 코드의 ApiException(예: EXTRACTION_FAILED)으로 실패하면 작업의 errorCode가 그 코드 그대로다")
    void apiExceptionCodeIsPassedThrough() {
        ai.failExtract(new com.teamplemate.shared.error.ApiException(
                com.teamplemate.shared.error.ErrorCode.EXTRACTION_FAILED));

        pipeline.execute(jobId, meetingId, roomId, fileId);

        assertThat(jobs.job(jobId).status).isEqualTo("FAILED");
        assertThat(jobs.job(jobId).errorCode).isEqualTo("EXTRACTION_FAILED");
    }

    @Test
    @DisplayName("AI가 잘못된 값을 줘도 작업이 실패하지 않는다: 모르는 결정 상태는 DEFERRED, 날짜가 아닌 dueAt과 0 이하 추정은 null")
    void normalizesBadAiValues() {
        ai.setExtracted(new com.teamplemate.meeting.port.ExtractedMinutes("요약",
                List.of(new com.teamplemate.meeting.port.ExtractedMinutes.Decision("정상", "DECIDED", List.of(0)),
                        new com.teamplemate.meeting.port.ExtractedMinutes.Decision("이상한 상태", "MAYBE", List.of(1)),
                        new com.teamplemate.meeting.port.ExtractedMinutes.Decision("상태 없음", null, List.of())),
                List.of(new com.teamplemate.meeting.port.ExtractedMinutes.TaskCandidate("c1", "나쁜 날짜", null, null,
                                "다음 주 금요일", List.of(), 0, List.of(), List.of()),
                        new com.teamplemate.meeting.port.ExtractedMinutes.TaskCandidate("c2", "음수 추정", null, null,
                                "2026-02-30", List.of(), -5, List.of(), List.of()),
                        new com.teamplemate.meeting.port.ExtractedMinutes.TaskCandidate("c3", "정상", null, null,
                                "2026-12-20", List.of(), 45, List.of(), List.of()))));

        pipeline.execute(jobId, meetingId, roomId, fileId);

        assertThat(jobs.job(jobId).status).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForList("select status from decisions where meeting_id = ? order by id", String.class,
                meetingId)).containsExactly("DECIDED", "DEFERRED", "DEFERRED");
        List<Map<String, Object>> candidates = new JsonMapper().readValue(jdbc.queryForObject(
                "select task_candidates::text from meeting_minutes where meeting_id = ?", String.class, meetingId),
                List.class);
        assertThat(candidates.get(0).get("dueAt")).isNull();
        assertThat(candidates.get(0).get("estimatedMinutes")).isNull();
        assertThat(candidates.get(1).get("dueAt")).isNull();
        assertThat(candidates.get(1).get("estimatedMinutes")).isNull();
        assertThat(candidates.get(2)).containsEntry("dueAt", "2026-12-20").containsEntry("estimatedMinutes", 45);
    }

    private void assertFailedAndReverted() {
        FakeMeetingJobPort.Job job = jobs.job(jobId);
        assertThat(job.status).isEqualTo("FAILED");
        assertThat(job.errorCode).isEqualTo("INTERNAL_ERROR");
        assertThat(jdbc.queryForObject("select count(*) from meeting_minutes where meeting_id = ?", Integer.class,
                meetingId)).isZero();
        assertThat(jdbc.queryForObject("select status from meetings where id = ?", String.class, meetingId))
                .isEqualTo("SCHEDULED");
    }
}
