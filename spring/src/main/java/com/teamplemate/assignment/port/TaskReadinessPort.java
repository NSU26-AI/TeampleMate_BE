package com.teamplemate.assignment.port;

import java.util.Collection;
import java.util.List;

public interface TaskReadinessPort {
    List<TaskLink> linkedTasks(long roomId, Collection<Long> rubricItemIds);
    record TaskLink(long rubricItemId, long taskId, boolean completed) { }
}
