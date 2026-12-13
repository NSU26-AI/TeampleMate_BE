/*
 * DB 오류를 통해 저장하려던 원문이 새지 않는지 확인하는 통합 테스트.
 * PostgreSQL은 제약 위반 시 DETAIL에 "Failing row contains (...)"처럼 행의 값을 담아 보내고,
 * pgjdbc는 기본값으로 이를 예외 메시지에 붙인다. Hibernate는 그 메시지를 로그에 남긴다.
 * 막으려는 문제: 고충 원문 같은 민감한 글이 예외 메시지와 로그에 남는 것(API 명세 1절, .claude/rules/spring.md).
 * application.properties의 logServerErrorDetail=false 설정을 고정한다.
 */
package com.teamplemate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import jakarta.persistence.EntityManager;
import java.io.PrintWriter;
import java.io.StringWriter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@Import(PostgresTestConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class DatabaseErrorDetailTest {

    // DB가 거절할 값. 예외와 로그 어디에도 나타나면 안 된다
    private static final String RAW_VALUE = "secret-raw-value-7f3a";

    private final JdbcTemplate jdbcTemplate;
    private final EntityManager entityManager;
    private final TransactionTemplate transaction;

    @Autowired
    DatabaseErrorDetailTest(JdbcTemplate jdbcTemplate, EntityManager entityManager,
                            PlatformTransactionManager transactionManager) {
        this.jdbcTemplate = jdbcTemplate;
        this.entityManager = entityManager;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    // 시험용 테이블은 이 테스트만 쓰며 끝나면 지운다. 길이 제약으로 위반을 일부러 만든다
    @BeforeEach
    void createTable() {
        jdbcTemplate.execute("create table test_error_detail "
                + "(content text constraint ck_test_error_detail check (length(content) < 5))");
    }

    @AfterEach
    void dropTable() {
        jdbcTemplate.execute("drop table if exists test_error_detail");
    }

    @Test
    @DisplayName("제약 위반이 나도 저장하려던 값은 예외 메시지와 로그에 남지 않는다")
    void rejectedValueIsNotExposed(CapturedOutput output) {
        // Hibernate를 거쳐야 SqlExceptionHelper의 로그까지 확인할 수 있다
        Throwable error = catchThrowable(() -> transaction.executeWithoutResult(status -> entityManager
                .createNativeQuery("insert into test_error_detail (content) values (?1)")
                .setParameter(1, RAW_VALUE)
                .executeUpdate()));

        // 스택 출력에는 cause와 suppressed의 메시지까지 모두 들어간다
        StringWriter trace = new StringWriter();
        assertThat(error).isNotNull();
        error.printStackTrace(new PrintWriter(trace));

        // 의도한 제약 위반이 맞고, 그 오류가 로그에도 찍혔는지 먼저 확인한다(빈 로그로 통과하지 않게)
        assertThat(trace.toString()).contains("ck_test_error_detail");
        assertThat(output.getAll()).contains("ck_test_error_detail");

        assertThat(trace.toString()).doesNotContain(RAW_VALUE);
        assertThat(output.getAll()).doesNotContain(RAW_VALUE);
    }
}
