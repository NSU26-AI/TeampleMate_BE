/*
 * DB 기반 설정을 고정하는 통합 테스트.
 * 애플리케이션 전체를 띄워 컨테이너 PostgreSQL에 연결하고, Flyway 적용과 JPA 설정을 확인한다.
 * 막으려는 문제: DB 연결이나 마이그레이션이 조용히 빠지는 것, JPA가 스키마를 마음대로 만들거나 바꾸는 것.
 */
package com.teamplemate;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

// @SpringBootTest: 실제 애플리케이션 컨텍스트를 띄운다. @Import로 테스트용 PostgreSQL 컨테이너를 더한다
@SpringBootTest
@Import(PostgresTestConfig.class)
class DatabaseFoundationTest {

    private final JdbcTemplate jdbcTemplate;
    private final Environment environment;

    // JUnit이 만드는 테스트 클래스는 생성자에 @Autowired를 붙여야 Spring 빈을 주입받는다
    @Autowired
    DatabaseFoundationTest(JdbcTemplate jdbcTemplate, Environment environment) {
        this.jdbcTemplate = jdbcTemplate;
        this.environment = environment;
    }

    @Test
    @DisplayName("빈 PostgreSQL에 연결해 Flyway가 적용된다")
    void connectsAndMigrates() {
        // H2 같은 대체 DB가 아니라 PostgreSQL 17에 붙었는지 확인한다
        assertThat(jdbcTemplate.queryForObject("select version()", String.class)).startsWith("PostgreSQL 17");
        // Flyway가 실행되면 이력 테이블이 생긴다. to_regclass는 테이블이 없으면 null을 돌려준다
        assertThat(jdbcTemplate.queryForObject(
                "select to_regclass('flyway_schema_history') is not null", Boolean.class)).isTrue();
    }

    @Test
    @DisplayName("JPA는 스키마를 만들지 않고 검사만 한다")
    void validatesOnly() {
        // 스키마 변경은 Flyway만 한다. create나 update가 켜지면 마이그레이션과 실제 스키마가 어긋난다
        assertThat(environment.getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("validate");
    }
}
