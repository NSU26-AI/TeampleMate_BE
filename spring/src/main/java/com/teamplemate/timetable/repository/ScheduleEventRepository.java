package com.teamplemate.timetable.repository;

import com.teamplemate.timetable.entity.ScheduleEvent;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ScheduleEventRepository extends JpaRepository<ScheduleEvent, Long> {
    List<ScheduleEvent> findByTimetableIdAndUserIdOrderByDayOfWeekAscStartTimeAscIdAsc(long timetableId, long userId);
    List<ScheduleEvent> findByTimetableIdAndUserId(long timetableId, long userId);
}
