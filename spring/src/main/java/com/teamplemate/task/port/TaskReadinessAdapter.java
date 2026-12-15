package com.teamplemate.task.port;

import com.teamplemate.assignment.port.TaskReadinessPort;
import com.teamplemate.task.repository.TaskRubricLinkRepository;
import java.util.Collection;
import java.util.List;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class TaskReadinessAdapter implements TaskReadinessPort {
    private final TaskRubricLinkRepository links;
    public TaskReadinessAdapter(TaskRubricLinkRepository links) { this.links = links; }
    @Override
    @Transactional(readOnly = true)
    public List<TaskLink> linkedTasks(long roomId, Collection<Long> rubricItemIds) {
        if (rubricItemIds == null || rubricItemIds.isEmpty()) return List.of();
        return links.findReadinessLinks(roomId, rubricItemIds).stream()
                .map(item -> new TaskLink(item.getRubricItemId(), item.getTaskId(), item.getCompleted())).toList();
    }
}
