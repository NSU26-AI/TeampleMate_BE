package com.teamplemate.user.repository;

import com.teamplemate.user.entity.User;
import java.time.Instant;
import java.util.List;
import java.util.Collection;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface UserRepository extends JpaRepository<User, Long> {
    interface UserSkillRow {
        Long getUserId();
        String getSkillKey();
    }

    @Query(value = """
            SELECT u.id AS "userId", s.skill_key AS "skillKey"
            FROM users u LEFT JOIN user_skills s ON s.user_id = u.id
            WHERE u.id IN (:userIds) AND u.status = 'ACTIVE'
            ORDER BY u.id, s.skill_key
            """, nativeQuery = true)
    List<UserSkillRow> findActiveSkillRows(@Param("userIds") Collection<Long> userIds);

    Optional<User> findByKakaoSubject(String subject);

    @Modifying
    @Query(value = """
        INSERT INTO users(kakao_subject, nickname, notification_enabled, status, created_at, updated_at)
        VALUES (:subject, :nickname, true, 'ACTIVE', :now, :now)
        ON CONFLICT (kakao_subject) DO NOTHING
        """, nativeQuery = true)
    void insertIfAbsent(@Param("subject") String subject, @Param("nickname") String nickname, @Param("now") Instant now);

    @Query(value = "SELECT skill_key FROM user_skills WHERE user_id = :id ORDER BY skill_key", nativeQuery = true)
    List<String> findSkillKeys(@Param("id") long id);

    @Modifying
    @Query(value = "DELETE FROM user_skills WHERE user_id = :userId", nativeQuery = true)
    void deleteSkills(@Param("userId") long userId);

    @Modifying
    @Query(value = "INSERT INTO user_skills(user_id, skill_key) VALUES (:userId, :skillKey)", nativeQuery = true)
    void insertSkill(@Param("userId") long userId, @Param("skillKey") String skillKey);
}
