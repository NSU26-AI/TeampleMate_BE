/*
 * 회의 정리 작업 어댑터(JobsMeetingJobAdapter, MeetingJobPort 구현)를 jobs 테이블 기준으로 고정한다(이슈 #109).
 *
 * 기준: MeetingJobPort 트랜잭션 계약. create는 호출자 트랜잭션에 참여(REQUIRED), advance/succeed/fail은 항상 새 트랜잭션
 *       (REQUIRES_NEW). 공개 가능한 오류 코드만 저장한다(A010: 프롬프트·스택 등 원시 오류 반환 금지).
 * 막으려는 잘못: 회의는 그대로인데 작업만 남는 것, afterCommit이나 비동기에서 부른 fail이 기록되지 않는 것,
 *               스택 조각·프롬프트가 error_code로 저장돼 화면에 새는 것, 끝난 작업이 다시 RUNNING으로 되돌아가는 것.
 * 어댑터는 BFakePortConfig의 @Primary FakeMeetingJobPort와 별개로 구체 클래스로 주입받는다.
 */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.meeting.port.JobsMeetingJobAdapter;
import com.teamplemate.meeting.port.MeetingJobPort;
import com.teamplemate.vote.VoteRows;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class JobsMeetingJobAdapterTest {

    // jobs.resource_id에는 FK가 없어 임의의 양수 회의 ID를 써도 된다
    private static final long MEETING_ID = 777L;

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private JobsMeetingJobAdapter adapter;
    @Autowired
    private PlatformTransactionManager txManager;
    @Autowired
    private ApplicationContext context;

    private long room;
    private long ownerUser;

    @BeforeEach
    void seed() {
        VoteRows.clear(jdbc);
        jdbc.execute("truncate table jobs restart identity cascade");
        room = VoteRows.room(jdbc);
        long owner = VoteRows.owner(jdbc, room);
        ownerUser = jdbc.queryForObject("select user_id from room_members where id = ?", Long.class, owner);
    }

    @Test
    @DisplayName("create는 kind=MEETING_PROCESS, status=QUEUED, room_id, resource_id=회의 ID로 jobs 행을 만든다")
    void createMakesQueuedMeetingJob() {
        long jobId = adapter.create(ownerUser, room, MEETING_ID);

        Map<String, Object> row = row(jobId);
        assertThat(row.get("kind")).isEqualTo("MEETING_PROCESS");
        assertThat(row.get("status")).isEqualTo("QUEUED");
        assertThat(row.get("room_id")).isEqualTo(room);
        assertThat(row.get("resource_id")).isEqualTo(MEETING_ID);
        assertThat(row.get("owner_user_id")).isEqualTo(ownerUser);
        assertThat(row.get("stage")).isNull();
    }

    @Test
    @DisplayName("advance는 RUNNING과 단계를 기록하고 CONVERT, STT, EXTRACT, ASSIGN으로 차례로 바뀐다")
    void advanceRecordsStages() {
        long jobId = adapter.create(ownerUser, room, MEETING_ID);

        for (String stage : new String[] {MeetingJobPort.CONVERT, MeetingJobPort.STT, MeetingJobPort.EXTRACT,
                MeetingJobPort.ASSIGN}) {
            adapter.advance(jobId, stage);
            assertThat(row(jobId).get("status")).isEqualTo("RUNNING");
            assertThat(row(jobId).get("stage")).isEqualTo(stage);
        }
        assertThat(row(jobId).get("started_at")).isNotNull();
    }

    @Test
    @DisplayName("succeed는 SUCCEEDED로 닫고 종료 시각을 남긴다")
    void succeedClosesJob() {
        long jobId = adapter.create(ownerUser, room, MEETING_ID);
        adapter.advance(jobId, MeetingJobPort.ASSIGN);

        adapter.succeed(jobId);

        assertThat(row(jobId).get("status")).isEqualTo("SUCCEEDED");
        assertThat(row(jobId).get("finished_at")).isNotNull();
        assertThat(row(jobId).get("error_code")).isNull();
    }

    @Test
    @DisplayName("fail은 공개 가능한 오류 코드는 그대로 저장한다")
    void failKeepsPublicCode() {
        long jobId = adapter.create(ownerUser, room, MEETING_ID);

        adapter.fail(jobId, "EXTRACTION_FAILED");

        assertThat(row(jobId).get("status")).isEqualTo("FAILED");
        assertThat(row(jobId).get("error_code")).isEqualTo("EXTRACTION_FAILED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"java.lang.NullPointerException at RecordingPipeline.run(RecordingPipeline.java:88)",
            "system prompt: 너는 팀플 도우미다", "secret-key provider failure", ""})
    @DisplayName("fail은 공개 가능한 코드가 아닌 문자열(스택 조각, 프롬프트 등)을 INTERNAL_ERROR로 바꿔 저장한다")
    void failRedactsUnknownCode(String raw) {
        long jobId = adapter.create(ownerUser, room, MEETING_ID);

        adapter.fail(jobId, raw);

        assertThat(row(jobId).get("status")).isEqualTo("FAILED");
        assertThat(row(jobId).get("error_code")).isEqualTo("INTERNAL_ERROR");
    }

    @Test
    @DisplayName("fail에 null이 와도 INTERNAL_ERROR로 저장한다")
    void failNullCode() {
        long jobId = adapter.create(ownerUser, room, MEETING_ID);

        adapter.fail(jobId, null);

        assertThat(row(jobId).get("error_code")).isEqualTo("INTERNAL_ERROR");
    }

    @Test
    @DisplayName("advance는 호출자 트랜잭션이 롤백돼도 남는다(REQUIRES_NEW)")
    void advanceSurvivesCallerRollback() {
        long jobId = adapter.create(ownerUser, room, MEETING_ID);

        inRolledBackTx(() -> adapter.advance(jobId, MeetingJobPort.STT));

        assertThat(row(jobId).get("status")).isEqualTo("RUNNING");
        assertThat(row(jobId).get("stage")).isEqualTo("STT");
    }

    @Test
    @DisplayName("succeed는 호출자 트랜잭션이 롤백돼도 남는다(REQUIRES_NEW)")
    void succeedSurvivesCallerRollback() {
        long jobId = adapter.create(ownerUser, room, MEETING_ID);
        adapter.advance(jobId, MeetingJobPort.ASSIGN);

        inRolledBackTx(() -> adapter.succeed(jobId));

        assertThat(row(jobId).get("status")).isEqualTo("SUCCEEDED");
    }

    @Test
    @DisplayName("fail은 호출자 트랜잭션이 롤백돼도 남는다(REQUIRES_NEW)")
    void failSurvivesCallerRollback() {
        long jobId = adapter.create(ownerUser, room, MEETING_ID);

        inRolledBackTx(() -> adapter.fail(jobId, "NO_VALID_CONTENT"));

        assertThat(row(jobId).get("status")).isEqualTo("FAILED");
        assertThat(row(jobId).get("error_code")).isEqualTo("NO_VALID_CONTENT");
    }

    @Test
    @DisplayName("create는 호출자 트랜잭션에 참여해, 롤백되면 작업 행도 같이 사라진다(REQUIRED)")
    void createRollsBackWithCaller() {
        inRolledBackTx(() -> adapter.create(ownerUser, room, MEETING_ID));

        assertThat(jdbc.queryForObject("select count(*) from jobs", Long.class)).isZero();
    }

    @Test
    @DisplayName("create는 호출자 트랜잭션이 커밋되면 남는다")
    void createCommitsWithCaller() {
        long jobId = new TransactionTemplate(txManager).execute(s -> adapter.create(ownerUser, room, MEETING_ID));

        assertThat(row(jobId).get("status")).isEqualTo("QUEUED");
    }

    @Test
    @DisplayName("이미 끝난 작업(SUCCEEDED)에 advance해도 상태와 단계가 바뀌지 않는다")
    void advanceOnSucceededJobIsNoop() {
        long jobId = adapter.create(ownerUser, room, MEETING_ID);
        adapter.advance(jobId, MeetingJobPort.ASSIGN);
        adapter.succeed(jobId);

        adapter.advance(jobId, MeetingJobPort.CONVERT);

        assertThat(row(jobId).get("status")).isEqualTo("SUCCEEDED");
        assertThat(row(jobId).get("stage")).isEqualTo("ASSIGN");
    }

    @Test
    @DisplayName("이미 끝난 작업(FAILED)에 advance, succeed해도 FAILED가 유지된다")
    void advanceOnFailedJobIsNoop() {
        long jobId = adapter.create(ownerUser, room, MEETING_ID);
        adapter.fail(jobId, "EXTRACTION_FAILED");

        adapter.advance(jobId, MeetingJobPort.STT);
        adapter.succeed(jobId);

        assertThat(row(jobId).get("status")).isEqualTo("FAILED");
        assertThat(row(jobId).get("error_code")).isEqualTo("EXTRACTION_FAILED");
    }

    @Test
    @DisplayName("회의 정리 포트의 실제 빈은 jobs 어댑터이고 '사용 불가(503)' 임시 어댑터는 빈이 아니다")
    void unavailableAdapterIsGone() {
        Map<String, MeetingJobPort> beans = context.getBeansOfType(MeetingJobPort.class);

        assertThat(beans.values()).noneMatch(b -> b.getClass().getSimpleName().startsWith("UnavailableMeetingJob"));
        assertThat(beans.values()).anyMatch(b -> b instanceof JobsMeetingJobAdapter);
    }

    // 트랜잭션을 열고 동작을 실행한 뒤 일부러 롤백한다. REQUIRES_NEW인 호출이 이 롤백에 휩쓸리지 않는지 확인하는 용도다
    private void inRolledBackTx(Runnable action) {
        new TransactionTemplate(txManager).executeWithoutResult(status -> {
            action.run();
            status.setRollbackOnly();
        });
    }

    private Map<String, Object> row(long jobId) {
        return jdbc.queryForMap("select * from jobs where id = ?", jobId);
    }
}
