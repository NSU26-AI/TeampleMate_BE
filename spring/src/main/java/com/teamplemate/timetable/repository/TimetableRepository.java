package com.teamplemate.timetable.repository;

import com.teamplemate.timetable.entity.Timetable;
import java.util.Optional;
import java.util.List;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TimetableRepository extends JpaRepository<Timetable, Long> {
    Optional<Timetable> findByIdAndUserId(long id, long userId);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from Timetable t where t.id = :id and t.userId = :userId")
    Optional<Timetable> lockByIdAndUserId(@Param("id") long id, @Param("userId") long userId);
    List<Timetable> findByUserIdAndState(long userId, Timetable.State state);
    Optional<Timetable> findFirstByUserIdAndStateOrderByVersionDesc(long userId, Timetable.State state);
    boolean existsByUserIdAndState(long userId, Timetable.State state);
    @Query("select coalesce(max(t.version), 0) from Timetable t where t.userId = :userId")
    int maxVersion(@Param("userId") long userId);
}
