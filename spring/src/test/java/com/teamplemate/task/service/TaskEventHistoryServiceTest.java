/*
 * TaskEventHistoryService(report가 읽는 업무 이력 조회)를 고정하는 통합 테스트. 실제 PostgreSQL(Testcontainers)을 쓴다.
 * 기준: 이슈 #68 Task 3. 방의 업무 이력만 (occurredAt, id) 순으로, 이벤트 내용을 그대로 TaskEventFact에 담아 준다.
 * 막으려는 것: 다른 방 업무의 이력이 한 팀의 기여 집계에 섞이는 일, 입력 순서(id 순)에 기대어 시각 순서가 깨지는 일,
 * 이력의 종류·행위자·payload가 변형되거나 사라지는 일.
 */
package com.teamplemate.task.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.task.entity.TaskEventKind;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
@Import(PostgresTestConfig.class)
class TaskEventHistoryServiceTest {

    private static final long ROOM = 9001L;
    private static final long OTHER_ROOM = 9002L;

    @Autowired TaskEventHistoryService history;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void reset() {
        // 다른 테스트가 남긴 업무와 이력이 섞이지 않게 비운다
        jdbc.execute("truncate table tasks cascade");
    }

    @Test
    @DisplayName("다른 방 업무의 이력은 나오지 않는다")
    void excludesOtherRoomEvents() {
        long mine = task(ROOM);
        long theirs = task(OTHER_ROOM);
        long mineEvent = event(mine, 11L, "CREATED", "{}", "2026-12-10T00:00:00Z");
        event(theirs, 22L, "CREATED", "{}", "2026-12-10T00:00:00Z");

        List<TaskEventFact> result = history.eventsOfRoom(ROOM);

        assertThat(result).extracting(TaskEventFact::id).containsExactly(mineEvent);
        assertThat(result).extracting(TaskEventFact::taskId).containsOnly(mine);
    }

    @Test
    @DisplayName("이력은 (occurredAt, id) 오름차순이다: 시각이 먼저, 같은 시각은 id 순")
    void ordersByOccurredAtThenId() {
        long t = task(ROOM);
        // 입력 순서(id 순)와 시각 순서가 일부러 다르다
        long late = event(t, 1L, "COMPLETED", "{}", "2026-12-12T00:00:00Z");
        long earlySecond = event(t, 1L, "ASSIGNED", "{}", "2026-12-10T00:00:00Z");
        long earlyFirstTie = event(t, 1L, "STEP_CHECKED", "{}", "2026-12-10T00:00:00Z");
        long mid = event(t, 1L, "EDITED", "{}", "2026-12-11T00:00:00Z");

        List<TaskEventFact> result = history.eventsOfRoom(ROOM);

        // 같은 시각(12-10)인 두 건은 먼저 저장된 id가 앞이다
        assertThat(result).extracting(TaskEventFact::id)
                .containsExactly(earlySecond, earlyFirstTie, mid, late);
    }

    @Test
    @DisplayName("종류, 행위자, 시각, payload가 TaskEventFact에 그대로 담긴다. 시스템 변경은 행위자가 null")
    void carriesKindActorPayloadAndTime() {
        long t = task(ROOM);
        long byMember = event(t, 33L, "DUE_CHANGED",
                "{\"before\":\"2026-12-20\",\"after\":\"2026-12-22\",\"stepCount\":3}", "2026-12-10T01:02:03Z");
        long bySystem = event(t, null, "ASSIGNED", "{\"memberId\":33}", "2026-12-11T00:00:00Z");

        List<TaskEventFact> result = history.eventsOfRoom(ROOM);

        assertThat(result).hasSize(2);
        TaskEventFact first = result.get(0);
        assertThat(first.id()).isEqualTo(byMember);
        assertThat(first.taskId()).isEqualTo(t);
        assertThat(first.actorMemberId()).isEqualTo(33L);
        assertThat(first.kind()).isEqualTo(TaskEventKind.DUE_CHANGED);
        assertThat(first.occurredAt()).isEqualTo(Instant.parse("2026-12-10T01:02:03Z"));
        // JSON 숫자는 Integer/Long 어느 쪽으로든 읽힐 수 있어 Number로 비교한다
        assertThat(first.payload()).containsEntry("before", "2026-12-20").containsEntry("after", "2026-12-22");
        assertThat(((Number) first.payload().get("stepCount")).longValue()).isEqualTo(3L);
        TaskEventFact second = result.get(1);
        assertThat(second.id()).isEqualTo(bySystem);
        assertThat(second.actorMemberId()).isNull();
        assertThat(second.kind()).isEqualTo(TaskEventKind.ASSIGNED);
    }

    @Test
    @DisplayName("이력이 없는 방은 빈 목록")
    void emptyWhenNoEvents() {
        task(ROOM);

        assertThat(history.eventsOfRoom(ROOM)).isEmpty();
    }

    private long task(long roomId) {
        return jdbc.queryForObject("""
                insert into tasks (room_id, title, required_skills, estimated_minutes, due_at, status,
                                   source, is_active, version, created_at, updated_at)
                values (?, '자료 조사', '[]'::jsonb, 60, '2026-12-20T00:00:00Z', 'TODO',
                        'MANUAL', true, 0, '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z')
                returning id
                """, Long.class, roomId);
    }

    private long event(long taskId, Long actor, String kind, String payloadJson, String occurredAt) {
        return jdbc.queryForObject("""
                insert into task_events (task_id, actor_member_id, kind, payload, occurred_at, created_at, updated_at)
                values (?, ?, ?, ?::jsonb, ?::timestamptz, '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z')
                returning id
                """, Long.class, taskId, actor, kind, payloadJson, occurredAt);
    }
}
