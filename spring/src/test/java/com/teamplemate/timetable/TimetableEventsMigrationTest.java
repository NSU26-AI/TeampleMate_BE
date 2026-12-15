package com.teamplemate.timetable;

import static org.assertj.core.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
class TimetableEventsMigrationTest {
    @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres"));

    @Test
    void existingDraftAndVersionClassesReceiveStableIdsWithoutChangingTimetables() {
        var source = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(source).target("202612151120").load().migrate();
        var jdbc = new JdbcTemplate(source);
        long user = jdbc.queryForObject("""
                INSERT INTO users(kakao_subject, nickname, status, created_at, updated_at)
                VALUES ('migration-owner', '이관시험', 'ACTIVE', now(), now()) RETURNING id
                """, Long.class);
        String parsed = "{\"events\":[{\"title\":\"자료구조\",\"location\":null,\"dayOfWeek\":2,\"startTime\":\"09:30\",\"endTime\":\"11:00\"}]}";
        for (int i = 0; i < 3; i++) {
            String state = new String[]{"DRAFT", "CONFIRMED", "ARCHIVED"}[i];
            jdbc.update("""
                    INSERT INTO timetables(user_id, version, state, parsed_result, created_at, updated_at)
                    VALUES (?, ?, ?, ?::jsonb, now(), now())
                    """, user, i + 1, state, parsed);
        }
        jdbc.update("INSERT INTO timetables(user_id, version, state, parsed_result, created_at, updated_at) VALUES (?, 4, 'DRAFT', NULL, now(), now())", user);
        var before = jdbc.queryForList("SELECT * FROM timetables ORDER BY id");
        var flyway = Flyway.configure().dataSource(source).load(); flyway.migrate();
        var rows = jdbc.queryForList("SELECT * FROM schedule_events ORDER BY id");
        assertThat(rows).hasSize(3);
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.get("kind")).isEqualTo("CLASS"); assertThat(row.get("recurrence")).isEqualTo("WEEKLY");
            assertThat(row.get("title")).isEqualTo("자료구조"); assertThat(row.get("location")).isNull();
            assertThat(row.get("timezone")).isEqualTo("Asia/Seoul"); assertThat(row.get("valid_from")).isNull();
        });
        assertThat(jdbc.queryForList("SELECT * FROM timetables ORDER BY id")).isEqualTo(before);
        flyway.migrate(); assertThat(jdbc.queryForList("SELECT * FROM schedule_events ORDER BY id")).isEqualTo(rows);
    }
}
