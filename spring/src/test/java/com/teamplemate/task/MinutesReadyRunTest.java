/*
 * 회의록 확정 시 에이전트 실행(MINUTES_READY) 생성과 AI 문맥의 수용 기준을 고정하는 통합 테스트(이슈 #85).
 * 대상: TaskCreationService.createFromMinutes, AgentRunService.claim이 돌려주는 context.
 * 기준: PRD 트리거 7종("회의 정리 후: 담당자 제안, 배분 이유"), F-10, API 명세 6절(회의 정리 후 이벤트가 실행을 만든다).
 *
 * 대상 할 일: 그 회의의 할 일 중 활성이고, DONE·CANCELLED가 아니고, 담당 제안 행이 하나도 없는 것.
 * 순서는 마감 빠른 순, 같으면 ID 순이고 문맥에는 앞의 3개만 담는다(한 실행의 쓰기 3회 제한).
 *
 * 막으려는 것: 확정은 됐는데 담당 제안 실행이 빠지는 일, 롤백됐는데 실행만 남는 일, 재시도가 실행을 늘리는 일,
 *              이미 제안한 할 일을 AI에 다시 넘기는 일, 다른 방의 할 일이 문맥에 새는 일.
 * 새 저장소 메서드나 문맥 제공자 클래스는 직접 부르지 않고 공개 동작(서비스 호출, agent_runs 행, claim)으로만 확인한다.
 * 실행의 자동 시작은 테스트 기본 설정으로 꺼져 있어, 실행은 QUEUED로 남고 테스트가 직접 claim한다.
 */
package com.teamplemate.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.task.port.AssigneeCandidatePort.AssigneeProfile;
import com.teamplemate.task.port.FakeAssigneeCandidatePort;
import com.teamplemate.task.service.TaskAssignmentService;
import com.teamplemate.task.service.TaskCreationService;
import com.teamplemate.task.service.TaskCreationService.ExistingTaskLink;
import com.teamplemate.task.service.TaskCreationService.MinutesCandidate;
import com.teamplemate.task.service.TaskCreationService.NewTaskCommand;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class MinutesReadyRunTest {

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    private static final long ME = 10L;
    private static final long MATE = 11L;
    private static final long MEETING = 30L;
    private static final long JOB = 40L;
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final Instant DUE = Instant.parse("2026-12-20T09:00:00Z");

    private final JdbcTemplate jdbc;
    private final TaskCreationService creation;
    private final TaskAssignmentService assignments;
    private final AgentRunService runs;
    private final FakeRoomClockPort clock;
    private final FakeAssigneeCandidatePort candidates;
    private final TransactionTemplate tx;

    @Autowired
    MinutesReadyRunTest(JdbcTemplate jdbc, TaskCreationService creation, TaskAssignmentService assignments,
            AgentRunService runs, FakeRoomClockPort clock, FakeAssigneeCandidatePort candidates,
            PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.creation = creation;
        this.assignments = assignments;
        this.runs = runs;
        this.clock = clock;
        this.candidates = candidates;
        this.tx = new TransactionTemplate(txManager);
    }

    @BeforeEach
    void reset() {
        jdbc.execute("truncate table followups, messages, agent_steps, agent_runs, task_rubric_links, "
                + "task_events, task_steps, task_assignments, tasks restart identity cascade");
        clock.clear();
        candidates.clear();
        for (long room : List.of(ROOM, OTHER_ROOM)) {
            clock.setRoomNow(room, NOW);
            clock.setRoomZone(room, ZoneId.of("Asia/Seoul"));
            candidates.setProfiles(room, List.of(
                    new AssigneeProfile(ME, Set.of(), 300, false),
                    new AssigneeProfile(MATE, Set.of(), 300, false)));
        }
    }

    // ---------------------------------------------------------------------------
    // 실행 생성
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("회의록을 확정하면 MINUTES_READY 실행이 하나 생긴다: 키=회의ID:버전, QUEUED, TEAM")
    void confirmCreatesOneRun() {
        confirm(1, candidate("c1", DUE, null), candidate("c2", DUE, null));

        assertThat(count("agent_runs")).isEqualTo(1);
        Map<String, Object> run = jdbc.queryForMap("select * from agent_runs");
        assertThat(run.get("room_id")).isEqualTo(ROOM);
        assertThat(run.get("trigger_kind")).isEqualTo(TriggerType.MINUTES_READY.name());
        assertThat(run.get("trigger_key")).isEqualTo("30:1");
        assertThat(run.get("status")).isEqualTo("QUEUED");
        assertThat(run.get("visibility")).isEqualTo("TEAM");
    }

    @Test
    @DisplayName("같은 회의록 버전을 다시 확정해도 실행은 늘지 않는다")
    void reconfirmDoesNotAddRun() {
        List<Long> first = confirm(1, candidate("c1", DUE, null));
        List<Long> second = confirm(1, candidate("c1", DUE, null));

        assertThat(second).isEqualTo(first);
        assertThat(count("agent_runs")).isEqualTo(1);
    }

    @Test
    @DisplayName("확정이 롤백되면 할 일도 실행도 남지 않는다(같은 트랜잭션)")
    void rollbackRemovesRun() {
        tx.executeWithoutResult(status -> {
            confirm(1, candidate("c1", DUE, null));
            // 롤백 전에는 실행이 만들어져 있어야 "롤백으로 사라졌다"는 아래 단언이 의미를 가진다
            assertThat(count("agent_runs")).isEqualTo(1);
            status.setRollbackOnly();
        });

        assertThat(count("tasks")).isZero();
        assertThat(count("agent_runs")).isZero();
    }

    @Test
    @DisplayName("전원 자원자에게 제안됐거나 기존 업무 연결만 있으면(새 업무 0건) 실행을 만들지 않는다")
    void allVolunteeredOrLinkedOnly() {
        confirm(1, candidate("c1", DUE, ME), candidate("c2", DUE, MATE));

        assertThat(count("task_assignments")).isEqualTo(2);
        assertThat(count("agent_runs")).isZero();

        // 후보를 기존 업무에 연결만 한 확정. 제안이 없는 업무라도 이 회의에서 만든 것이 아니다
        long existing = creation.createManual(ROOM, ME, new NewTaskCommand("이미 있는 업무", null, DUE, null,
                List.of(), 90, List.of("조사"), List.of(), null));
        List<Long> created = creation.createFromMinutes(ROOM, 31L, 1, 41L, ME,
                List.of(candidate("c1", DUE, null)), List.of(new ExistingTaskLink("c1", existing)));

        assertThat(created).isEmpty();
        assertThat(count("agent_runs")).isZero();
    }

    @Test
    @DisplayName("이전 확정의 미제안 업무가 남아 있어도 새 업무가 전부 자원자에게 제안되면 실행을 만들지 않는다")
    void olderUnofferedTaskDoesNotAddRun() {
        // 회의 30에 담당 제안이 없는 업무를 먼저 둔다(이때 실행 30:1이 하나 생긴다)
        confirm(1, candidate("old", DUE, null));
        assertThat(count("agent_runs")).isEqualTo(1);

        // 버전 2의 새 업무는 모두 자원자에게 바로 제안된다. 회의에 남은 미제안 업무는 이번 확정의 것이 아니므로
        // "이번에 만든 업무 중 미제안이 있는가" 조건(ids.contains)이 빠지면 실행이 늘어 여기서 걸린다
        confirm(2, candidate("new1", DUE, ME), candidate("new2", DUE, MATE));

        assertThat(count("task_assignments")).isEqualTo(2);
        assertThat(jdbc.queryForList("select trigger_key from agent_runs", String.class)).containsExactly("30:1");
    }

    @Test
    @DisplayName("자원자가 없는 확정은 실행만 만들고 담당 후보를 조회하지 않는다(점수 계산은 에이전트 실행 때)")
    void confirmWithoutVolunteerDoesNotCallCandidates() {
        confirm(1, candidate("c1", DUE, null), candidate("c2", DUE, null));

        assertThat(count("agent_runs")).isEqualTo(1);
        assertThat(candidates.calls()).isEmpty();
        assertThat(count("task_assignments")).isZero();
    }

    @Test
    @DisplayName("회의록 버전이 1보다 작으면 400(VALIDATION_ERROR)이고 아무것도 만들지 않는다")
    void versionBelowOneIsRejected() {
        assertThatThrownBy(() -> confirm(0, candidate("c1", DUE, null)))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_ERROR));

        assertThat(count("tasks")).isZero();
        assertThat(count("agent_runs")).isZero();
    }

    // ---------------------------------------------------------------------------
    // AI에 넘기는 문맥
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("문맥에는 마감 빠른 순(같으면 ID 순)으로 할 일 3개만 담는다")
    void contextIsEarliestThree() {
        // 만든 순서(=ID 순)와 마감 순서를 어긋나게 둔다. b와 c는 마감이 같아 ID가 작은 b가 먼저다
        List<Long> ids = confirm(1,
                candidate("a", DUE.plusSeconds(3 * 86_400), null),
                candidate("b", DUE.plusSeconds(86_400), null),
                candidate("c", DUE.plusSeconds(86_400), null),
                candidate("d", DUE, null));

        assertThat(claimContext(onlyMinutesRun()).get("taskIds"))
                .isEqualTo(joined(ids.get(3), ids.get(1), ids.get(2)));
    }

    @Test
    @DisplayName("문맥에서 제안 행이 있는 것(거절된 것 포함), DONE, CANCELLED, 비활성 할 일은 뺀다")
    void contextExcludesOfferedAndCancelled() {
        List<Long> ids = confirm(1,
                candidate("proposed", DUE, null),
                candidate("rejected", DUE, null),
                candidate("done", DUE, null),
                candidate("cancelled", DUE, null),
                candidate("inactive", DUE, null),
                candidate("target", DUE.plusSeconds(86_400), null));
        assignments.proposeDirect(ROOM, ids.get(0), MATE, "테스트 준비", false);
        assignments.proposeDirect(ROOM, ids.get(1), MATE, "테스트 준비", false);
        jdbc.update("update task_assignments set status = 'REJECTED' where task_id = ?", ids.get(1));
        // 상태 변경 경로와 무관하게 조회 조건만 확인하려고 DB를 직접 바꾼다
        jdbc.update("update tasks set status = 'DONE' where id = ?", ids.get(2));
        jdbc.update("update tasks set status = 'CANCELLED' where id = ?", ids.get(3));
        jdbc.update("update tasks set is_active = false where id = ?", ids.get(4));

        assertThat(claimContext(onlyMinutesRun()).get("taskIds")).isEqualTo(joined(ids.get(5)));
    }

    @Test
    @DisplayName("새 버전을 확정하면 키=회의ID:2인 실행이 생기고 이미 제안한 할 일은 문맥에 없다")
    void newVersionSkipsOffered() {
        List<Long> ids = confirm(1, candidate("c1", DUE, null), candidate("c2", DUE, null));
        assignments.proposeDirect(ROOM, ids.get(0), MATE, "테스트 준비", false);

        confirm(2, candidate("c1", DUE, null), candidate("c2", DUE, null));

        assertThat(jdbc.queryForList("select trigger_key from agent_runs order by id", String.class))
                .containsExactly("30:1", "30:2");
        long second = jdbc.queryForObject("select id from agent_runs where trigger_key = '30:2'", Long.class);
        assertThat(claimContext(second).get("taskIds")).isEqualTo(joined(ids.get(1)));
    }

    @Test
    @DisplayName("키 형식이 틀렸거나 다른 방의 회의면 문맥에 할 일을 담지 않는다")
    void badKeyGivesEmptyContext() {
        List<Long> ids = confirm(1, candidate("c1", DUE, null));
        // 대조군: 올바른 키는 문맥이 채워진다. 이것이 없으면 제공자가 없어도 아래 단언이 통과해 버린다
        assertThat(claimContext(onlyMinutesRun()).get("taskIds")).isEqualTo(joined(ids.get(0)));

        for (String key : List.of("x", "30", "30:x")) {
            long runId = runs.start(ROOM, TriggerType.MINUTES_READY, key);
            // nowAt은 AgentRunService가 항상 넣는다. 제공자의 몫은 비어 있어야 한다
            assertThat(claimContext(runId)).as("키 %s", key).containsOnlyKeys("nowAt");
        }

        // 회의 30의 할 일은 방 1의 것이다. 방 2의 실행에는 보이면 안 된다
        long otherRoomRun = runs.start(OTHER_ROOM, TriggerType.MINUTES_READY, "30:1");
        assertThat(claimContext(otherRoomRun)).containsOnlyKeys("nowAt");
    }

    // ---------------------------------------------------------------------------
    // 준비 도우미
    // ---------------------------------------------------------------------------

    // 방 1의 회의 30을 주어진 회의록 버전으로 확정한다(기존 업무 연결 없음)
    private List<Long> confirm(int minutesVersion, MinutesCandidate... accepted) {
        return creation.createFromMinutes(ROOM, MEETING, minutesVersion, JOB, ME, List.of(accepted), List.of());
    }

    private static MinutesCandidate candidate(String key, Instant dueAt, Long volunteerMemberId) {
        return new MinutesCandidate(key, "회의 업무 " + key, null, volunteerMemberId, dueAt, List.of(), 90,
                List.of("조사"), List.of());
    }

    private long onlyMinutesRun() {
        return jdbc.queryForObject("select id from agent_runs where trigger_kind = 'MINUTES_READY'", Long.class);
    }

    // AI 서버에 넘어가는 문맥을 실제 경로(실행 점유)로 얻는다
    private Map<String, String> claimContext(long runId) {
        return runs.claim(runId).orElseThrow().context();
    }

    private static String joined(Long... ids) {
        return String.join(",", java.util.Arrays.stream(ids).map(String::valueOf).toList());
    }

    private int count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
    }
}
