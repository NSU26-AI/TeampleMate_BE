package com.teamplemate.assignment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.teamplemate.assignment.dto.ReadinessResponse.Status;
import com.teamplemate.assignment.entity.Assignment;
import com.teamplemate.assignment.entity.AssignmentState;
import com.teamplemate.assignment.entity.RubricItem;
import com.teamplemate.assignment.port.TaskReadinessPort;
import com.teamplemate.assignment.repository.AssignmentRepository;
import com.teamplemate.assignment.repository.RubricItemRepository;
import com.teamplemate.assignment.service.ReadinessService;
import com.teamplemate.shared.port.RoomClockPort;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class ReadinessServiceTest {
    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");

    @Test
    void aggregatesOnlyLinkedTaskCompletionAndReturnsEmptyForUnlinkedRubric() {
        var assignments = mock(AssignmentRepository.class);
        var rubrics = mock(RubricItemRepository.class);
        Assignment assignment = mock(Assignment.class);
        when(assignment.getId()).thenReturn(9L);
        when(assignment.state()).thenReturn(AssignmentState.CONFIRMED);
        when(assignments.findByRoomId(7L)).thenReturn(Optional.of(assignment));

        RubricItem first = rubric(11L, "문제 정의", "10.00");
        RubricItem second = rubric(12L, "발표 자료", null);
        when(rubrics.findByAssignmentIdOrderByPositionAscIdAsc(9L)).thenReturn(List.of(first, second));
        TaskReadinessPort tasks = (roomId, ids) -> List.of(
                new TaskReadinessPort.TaskLink(11L, 101L, true),
                new TaskReadinessPort.TaskLink(11L, 102L, false));
        RoomClockPort clock = new RoomClockPort() {
            @Override public Instant roomNow(long roomId) { return NOW; }
            @Override public java.time.ZoneId roomZone(long roomId) { return java.time.ZoneId.of("UTC"); }
        };

        var service = new ReadinessService(assignments, rubrics, tasks, null, clock, new JsonMapper());
        var result = service.forAgent(7L);

        assertThat(result.checkedAt()).isEqualTo(NOW);
        assertThat(result.items()).extracting("status").containsExactly(Status.INSUFFICIENT, Status.EMPTY);
        assertThat(result.items().getFirst().completedTaskCount()).isEqualTo(1);
        assertThat(result.items().getFirst().totalTaskCount()).isEqualTo(2);
        assertThat(result.items().getFirst().remainingTaskIds()).containsExactly("102");
        assertThat(result.items().getFirst().points()).isEqualByComparingTo("10.00");
        assertThat(result.items().getLast().remainingTaskIds()).isEmpty();
    }

    private static RubricItem rubric(long id, String title, String points) {
        RubricItem item = mock(RubricItem.class);
        when(item.getId()).thenReturn(id);
        when(item.title()).thenReturn(title);
        when(item.points()).thenReturn(points == null ? null : new BigDecimal(points));
        return item;
    }
}
