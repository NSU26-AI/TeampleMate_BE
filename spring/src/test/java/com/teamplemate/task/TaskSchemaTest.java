/*
 * 할 일 테이블(V..__b_task_tables.sql)과 엔티티의 불변식을 고정하는 통합 테스트.
 * 막으려는 문제: 서비스 코드에 빈틈이 있어도 업무 하나에 열린 제안이나 수락 담당이 두 개 생기는 것,
 * 재시도로 같은 업무가 두 번 만들어지는 것, 끝난 제안이 다시 수락되는 것(설계 §4, ERD 4절).
 *
 * 제약 검사는 엔티티를 거치지 않고 SQL로 직접 넣는다. DB가 스스로 막는지 확인해야 하기 때문이다.
 * 방, 팀원, 작업 ID는 아무 숫자나 쓴다. A 도메인 테이블에는 FK를 걸지 않기로 했으므로 성공해야 한다.
 */
package com.teamplemate.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.task.entity.Task;
import com.teamplemate.task.entity.TaskAssignment;
import com.teamplemate.task.repository.TaskAssignmentRepository;
import com.teamplemate.task.repository.TaskRepository;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@Import(PostgresTestConfig.class)
class TaskSchemaTest {

    private static final long ROOM_ID = 1L;
    /** 시각은 고정값을 쓴다. */
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");

    private final JdbcTemplate jdbc;
    private final TaskRepository tasks;
    private final TaskAssignmentRepository assignments;
    private final TransactionTemplate tx;

    @Autowired
    TaskSchemaTest(JdbcTemplate jdbc, TaskRepository tasks, TaskAssignmentRepository assignments,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.tasks = tasks;
        this.assignments = assignments;
        this.tx = new TransactionTemplate(transactionManager);
    }

    @Test
    @DisplayName("열린 제안은 업무당 1개")
    void oneOpenProposalPerTask() {
        long taskId = insertTask();
        insertAssignment(taskId, 10L, "PROPOSED");

        assertThatThrownBy(() -> insertAssignment(taskId, 11L, "PROPOSED"))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    @DisplayName("수락한 담당은 업무당 1개")
    void oneAcceptedAssigneePerTask() {
        long taskId = insertTask();
        insertAssignment(taskId, 10L, "ACCEPTED");

        assertThatThrownBy(() -> insertAssignment(taskId, 11L, "ACCEPTED"))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    @DisplayName("현재 담당이 있어도 새 제안을 열 수 있고, 끝난 이력은 여러 개 남는다")
    void historyAndReassignmentAreAllowed() {
        long taskId = insertTask();

        // 유니크 인덱스가 부분 인덱스가 아니면 여기서 실패한다
        insertAssignment(taskId, 10L, "ACCEPTED");
        insertAssignment(taskId, 11L, "PROPOSED");
        insertAssignment(taskId, 12L, "REJECTED");
        insertAssignment(taskId, 13L, "REJECTED");
        insertAssignment(taskId, 14L, "SUPERSEDED");
        insertAssignment(taskId, 15L, "SUPERSEDED");

        assertThat(jdbc.queryForObject(
                "select count(*) from task_assignments where task_id = ?", Long.class, taskId)).isEqualTo(6L);
    }

    @Test
    @DisplayName("같은 작업 ID와 후보 키는 한 번만")
    void originIsUnique() {
        String key = UUID.randomUUID().toString();
        insertTask("TODO", "MEETING", 100L, key);
        // 같은 작업의 다른 후보, 다른 작업의 같은 후보 키는 서로 다른 업무다
        insertTask("TODO", "MEETING", 100L, key + "-2");
        insertTask("TODO", "MEETING", 101L, key);

        assertThatThrownBy(() -> insertTask("TODO", "MEETING", 100L, key))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    @DisplayName("작업에서 나오지 않은 업무는 작업 ID와 후보 키 없이 여러 개 만들 수 있다")
    void manualTasksHaveNoOrigin() {
        long first = insertTask();
        long second = insertTask();

        assertThat(second).isNotEqualTo(first);
    }

    // 한쪽만 있으면 UNIQUE가 중복을 막지 못한다(NULL이 섞인 조합은 서로 다른 값)
    @Test
    @DisplayName("작업 ID와 후보 키는 둘 다 있거나 둘 다 없어야 한다")
    void originColumnsMustBePaired() {
        assertThatThrownBy(() -> insertTask("TODO", "MEETING", 40L, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertTask("TODO", "MEETING", null, "c1"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("상태값은 CHECK: 할 일 상태")
    void taskStatusIsChecked() {
        assertCheckViolation(() -> insertTask("DOING", "MANUAL", null, null));
    }

    @Test
    @DisplayName("상태값은 CHECK: 할 일 source")
    void taskSourceIsChecked() {
        assertCheckViolation(() -> insertTask("TODO", "CHAT", null, null));
    }

    @Test
    @DisplayName("상태값은 CHECK: 담당 제안 상태")
    void assignmentStatusIsChecked() {
        long taskId = insertTask();

        assertCheckViolation(() -> insertAssignment(taskId, 10L, "WAITING"));
    }

    @Test
    @DisplayName("상태값은 CHECK: 업무 이력 kind")
    void eventKindIsChecked() {
        long taskId = insertTask();
        insertEvent(taskId, "CREATED");

        assertCheckViolation(() -> insertEvent(taskId, "DELETED"));
    }

    @Test
    @DisplayName("없는 업무를 가리키는 담당 제안은 저장할 수 없다")
    void assignmentRequiresTask() {
        assertThatThrownBy(() -> insertAssignment(Long.MAX_VALUE, 10L, "PROPOSED"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("foreign key constraint");
    }

    @Test
    @DisplayName("현재 담당은 실제 담당 제안 행만 가리킨다")
    void currentAssignmentRequiresRow() {
        long taskId = insertTask();

        assertThatThrownBy(() -> jdbc.update(
                "update tasks set current_assignment_id = ? where id = ?", Long.MAX_VALUE, taskId))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("foreign key constraint");
    }

    @Test
    @DisplayName("업무와 평가 항목은 한 번만 연결된다")
    void rubricLinkIsUnique() {
        long taskId = insertTask();
        insertRubricLink(taskId, 5L);
        insertRubricLink(taskId, 6L);

        assertThatThrownBy(() -> insertRubricLink(taskId, 5L))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    @DisplayName("REJECTED 제안은 수락할 수 없다")
    void rejectedProposalCannotBeAccepted() {
        long id = insertAssignment(insertTask(), 10L, "PROPOSED");
        TaskAssignment assignment = assignments.findById(id).orElseThrow();
        assignment.reject("시험 주간이라 어렵습니다", NOW);

        assertInvalidState(() -> assignment.accept(NOW));
    }

    @Test
    @DisplayName("열린 제안이 아니면 거절할 수 없고, 수락한 담당만 이관할 수 있다")
    void transitionsRequireMatchingStatus() {
        TaskAssignment accepted = assignments
                .findById(insertAssignment(insertTask(), 10L, "ACCEPTED")).orElseThrow();
        TaskAssignment proposed = assignments
                .findById(insertAssignment(insertTask(), 10L, "PROPOSED")).orElseThrow();

        assertInvalidState(() -> accepted.reject("늦은 거절", NOW));
        assertInvalidState(() -> proposed.supersede(NOW));
    }

    @Test
    @DisplayName("취소된 업무에는 변경을 할 수 없다(409)")
    void cancelledTaskIsClosed() {
        Task task = tasks.findById(insertTask("CANCELLED", "MANUAL", null, null)).orElseThrow();

        assertThatThrownBy(task::requireOpen)
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code().status().value()).isEqualTo(409));
    }

    @Test
    @DisplayName("다른 방의 업무는 조회되지 않는다(404의 근거)")
    void taskLookupIsScopedByRoom() {
        long taskId = insertTask();

        assertThat(tasks.findByIdAndRoomId(taskId, ROOM_ID)).isPresent();
        assertThat(tasks.findByIdAndRoomId(taskId, ROOM_ID + 1)).isEmpty();
        // 잠금 조회는 트랜잭션 안에서만 할 수 있다
        tx.executeWithoutResult(status -> {
            assertThat(tasks.findForUpdate(taskId, ROOM_ID)).isPresent();
            assertThat(tasks.findForUpdate(taskId, ROOM_ID + 1)).isEmpty();
        });
    }

    private static void assertCheckViolation(Runnable insert) {
        assertThatThrownBy(insert::run)
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("check constraint");
    }

    private static void assertInvalidState(Runnable transition) {
        assertThatThrownBy(transition::run)
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE));
    }

    private long insertTask() {
        return insertTask("TODO", "MANUAL", null, null);
    }

    private long insertTask(String status, String source, Long originJobId, String originCandidateKey) {
        return jdbc.queryForObject("""
                insert into tasks (room_id, title, required_skills, estimated_minutes, due_at, status,
                                   source, is_active, version, origin_job_id, origin_candidate_key,
                                   created_at, updated_at)
                values (?, '자료 조사', '[]'::jsonb, 60, '2026-12-20T00:00:00Z', ?,
                        ?, true, 0, ?, ?,
                        '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z')
                returning id
                """, Long.class, ROOM_ID, status, source, originJobId, originCandidateKey);
    }

    private long insertAssignment(long taskId, long memberId, String status) {
        return jdbc.queryForObject("""
                insert into task_assignments (task_id, member_id, status, reason, score_snapshot,
                                              volunteered, proposed_at, created_at, updated_at)
                values (?, ?, ?, '가용 시간이 가장 많습니다',
                        '{"score":1.0,"ruleVersion":"v1","skillMatch":1,"availableMinutes":120,"assignedMinutes":60}'::jsonb,
                        false, '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z')
                returning id
                """, Long.class, taskId, memberId, status);
    }

    private void insertEvent(long taskId, String kind) {
        jdbc.update("""
                insert into task_events (task_id, kind, payload, occurred_at, created_at, updated_at)
                values (?, ?, '{}'::jsonb,
                        '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z')
                """, taskId, kind);
    }

    private void insertRubricLink(long taskId, long rubricItemId) {
        jdbc.update("""
                insert into task_rubric_links (task_id, rubric_item_id, created_at, updated_at)
                values (?, ?, '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z')
                """, taskId, rubricItemId);
    }
}
