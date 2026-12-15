package com.teamplemate.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.OffsetDateTime;

public final class DemoRoomAdmin {
    private DemoRoomAdmin() { }

    public record State(long roomId, boolean demo, OffsetDateTime clockAt, int version) { }

    public static State setDemo(Connection connection, long roomId, boolean enabled) throws SQLException {
        if (roomId <= 0 || connection.getAutoCommit()) throw new IllegalArgumentException("방 ID와 트랜잭션이 필요합니다.");
        State current;
        try (var query = connection.prepareStatement("""
                SELECT id, is_demo, demo_clock_at, version FROM rooms WHERE id = ? FOR UPDATE
                """)) {
            query.setLong(1, roomId);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw new IllegalArgumentException("방을 찾을 수 없습니다.");
                current = state(rows);
            }
        }
        if (current.demo() == enabled) return current;
        try (var update = connection.prepareStatement("""
                UPDATE rooms SET is_demo = ?, demo_clock_at = CASE WHEN ? THEN now() ELSE NULL END,
                    version = version + 1, updated_at = now() WHERE id = ?
                RETURNING id, is_demo, demo_clock_at, version
                """)) {
            update.setBoolean(1, enabled);
            update.setBoolean(2, enabled);
            update.setLong(3, roomId);
            try (var rows = update.executeQuery()) {
                if (!rows.next()) throw new SQLException("방 상태를 변경하지 못했습니다.");
                return state(rows);
            }
        }
    }

    private static State state(java.sql.ResultSet row) throws SQLException {
        return new State(row.getLong("id"), row.getBoolean("is_demo"),
                row.getObject("demo_clock_at", OffsetDateTime.class), row.getInt("version"));
    }

    public static void main(String[] args) throws SQLException {
        if (args.length != 2 || !args[0].matches("[1-9][0-9]{0,18}")
                || !(args[1].equals("true") || args[1].equals("false"))) {
            throw new IllegalArgumentException("demoRoomId와 demoEnabled(true 또는 false)가 필요합니다.");
        }
        long roomId = Long.parseLong(args[0]);
        String url = required("DB_URL");
        String user = required("DB_USERNAME");
        String password = required("DB_PASSWORD");
        try (var connection = DriverManager.getConnection(url, user, password)) {
            connection.setAutoCommit(false);
            try {
                State result = setDemo(connection, roomId, Boolean.parseBoolean(args[1]));
                connection.commit();
                System.out.println(result);
            } catch (SQLException | RuntimeException ex) {
                connection.rollback();
                throw ex;
            }
        }
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(key + " 환경변수가 필요합니다.");
        return value;
    }
}
