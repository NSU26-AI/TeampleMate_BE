package com.teamplemate.db;

import org.flywaydb.core.Flyway;

/** API를 시작하지 않고 저장소의 공통 마이그레이션만 검증·적용한다. */
public final class DatabaseMigration {
    private DatabaseMigration() {}

    public static void main(String[] args) {
        String password = System.getenv("DB_PASSWORD");
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException("DB_PASSWORD 환경변수가 필요합니다.");
        }
        String port = environment("DB_PORT", "5432");
        Flyway flyway = Flyway.configure()
                .dataSource(environment("DB_URL", "jdbc:postgresql://localhost:" + port + "/teamplemate"),
                        environment("DB_USERNAME", "teamplemate"), password)
                .locations("classpath:db/migration")
                .validateMigrationNaming(true)
                .cleanDisabled(true)
                .outOfOrder(Boolean.getBoolean("db.migration.outOfOrder"))
                .load();
        flyway.migrate();
        flyway.validate();
        System.out.println("Flyway: 모든 마이그레이션 적용 및 검증 완료");
    }

    private static String environment(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value;
    }
}
