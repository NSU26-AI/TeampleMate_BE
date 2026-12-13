/*
 * 통합 테스트가 함께 쓰는 PostgreSQL 컨테이너 설정.
 * DB가 필요한 @SpringBootTest는 @Import(PostgresTestConfig.class)로 가져다 쓴다.
 * H2는 PostgreSQL 전용 타입(jsonb, pgvector 등)을 재현하지 못하므로 쓰지 않는다(.claude/rules/spring.md).
 * 실행하려면 Docker가 켜져 있어야 한다.
 */
package com.teamplemate;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
// Testcontainers 2.x의 새 패키지다. 옛 org.testcontainers.containers.PostgreSQLContainer는 쓰지 않는다
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

// @TestConfiguration: 테스트에서 @Import 했을 때만 적용되는 설정 클래스
@TestConfiguration(proxyBeanMethods = false)
public class PostgresTestConfig {

    /**
     * 테스트용 PostgreSQL 17(pgvector 포함) 컨테이너. 시작과 종료는 Spring이 빈 생명주기에 맞춰 처리한다.
     *
     * <p>@ServiceConnection이 컨테이너의 접속 주소, 계정, 비밀번호를 DataSource에 자동으로 넣어 주므로
     * application.properties의 spring.datasource.* 값보다 우선한다. 개발자 PC의 DB는 건드리지 않는다.
     *
     * @return 아직 시작되지 않은 컨테이너(Spring이 시작한다)
     */
    @Bean
    @ServiceConnection
    PostgreSQLContainer postgresContainer() {
        // pgvector 이미지는 공식 postgres 이미지와 이름이 달라서, 호환 이미지라고 알려 줘야 컨테이너가 받아들인다
        return new PostgreSQLContainer(
                DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres"));
    }
}
