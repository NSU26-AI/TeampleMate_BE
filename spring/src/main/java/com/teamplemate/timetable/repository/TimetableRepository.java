package com.teamplemate.timetable.repository;

import com.teamplemate.timetable.entity.Timetable;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TimetableRepository extends JpaRepository<Timetable, Long> {
    Optional<Timetable> findByIdAndUserId(long id, long userId);
    Optional<Timetable> findFirstByUserIdAndStateOrderByVersionDesc(long userId, Timetable.State state);
    @Query("select coalesce(max(t.version), 0) from Timetable t where t.userId = :userId")
    int maxVersion(@Param("userId") long userId);
}
