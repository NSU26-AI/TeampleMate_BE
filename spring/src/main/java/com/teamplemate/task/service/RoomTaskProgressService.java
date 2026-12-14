package com.teamplemate.task.service;

import com.teamplemate.task.repository.TaskRepository;
import java.util.Collection;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RoomTaskProgressService {
    private final TaskRepository tasks;
    public RoomTaskProgressService(TaskRepository tasks) { this.tasks = tasks; }

    @Transactional(readOnly = true)
    public Map<Long, Integer> progressByRoom(Collection<Long> roomIds) {
        if (roomIds.isEmpty()) return Map.of();
        return tasks.countRoomSteps(roomIds).stream().collect(Collectors.toMap(
                TaskRepository.RoomStepCount::getRoomId,
                count -> count.getTotalSteps() == 0 ? 0
                        : (int) (count.getCompletedSteps() * 100 / count.getTotalSteps())));
    }
}
