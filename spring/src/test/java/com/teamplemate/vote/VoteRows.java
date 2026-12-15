/* 투표 테스트가 함께 쓰는 선행 데이터(users, rooms, room_members, tasks)를 SQL로 넣는다. */
package com.teamplemate.vote;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

public final class VoteRows {

    private VoteRows() {
    }

    /** 투표·방 관련 테이블을 비운다. 다른 테스트가 남긴 행과 섞이지 않게 한다. */
    public static void clear(JdbcTemplate jdbc) {
        jdbc.execute("truncate table rule_proposals, proposal_reviews, proposal_approvals, complaints, ballots, vote_eligible_members, vote_options, votes, messages, agent_steps, "
                + "agent_runs, task_events, task_steps, task_assignments, tasks, rooms, room_members, users "
                + "restart identity cascade");
    }

    /** 방은 활성 방장이 있어야 커밋되므로(DB 트리거) 방장까지 한 트랜잭션에서 넣는다. */
    public static long room(JdbcTemplate jdbc) {
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        return tx.execute(status -> {
            long roomId = jdbc.queryForObject("insert into rooms (name, phase, deadline_at, version, created_at, "
                    + "updated_at) values ('팀플', 'IN_PROGRESS', now() + interval '7 days', 1, now(), now()) "
                    + "returning id", Long.class);
            long ownerId = member(jdbc, roomId, "방장", "ACTIVE");
            jdbc.update("update room_members set role = 'OWNER' where id = ?", ownerId);
            jdbc.update("update rooms set owner_member_id = ? where id = ?", ownerId, roomId);
            return roomId;
        });
    }

    public static long owner(JdbcTemplate jdbc, long roomId) {
        return jdbc.queryForObject("select owner_member_id from rooms where id = ?", Long.class, roomId);
    }

    public static long member(JdbcTemplate jdbc, long roomId, String nickname, String status) {
        long userId = jdbc.queryForObject("insert into users (kakao_subject, nickname, status, created_at, "
                + "updated_at) values (?, ?, 'ACTIVE', now(), now()) returning id", Long.class,
                "kakao-" + nickname + "-" + roomId, nickname);
        return jdbc.queryForObject("insert into room_members (room_id, user_id, nickname, role, status, "
                + "schedule_consent_at, contribution_notice_at, joined_at, created_at, updated_at) "
                + "values (?, ?, ?, 'MEMBER', ?, now(), now(), now(), now(), now()) returning id", Long.class,
                roomId, userId, nickname, status);
    }

    public static long task(JdbcTemplate jdbc, long roomId, String title) {
        long taskId = jdbc.queryForObject("insert into tasks (room_id, title, required_skills, estimated_minutes, due_at, "
                + "status, source, is_active, version, created_at, updated_at) values (?, ?, '[]'::jsonb, 60, "
                + "now() + interval '1 day', 'TODO', 'MANUAL', true, 1, now(), now()) returning id", Long.class,
                roomId, title);
        // 업무는 단계가 최소 1개다(ERD 4절). 조회가 단계 수로 진행률을 계산한다
        jdbc.update("insert into task_steps (task_id, text, position, created_at, updated_at) "
                + "values (?, '초안', 0, now(), now())", taskId);
        return taskId;
    }

    /** 규칙 투표가 가리킬 데이터 패턴 제안 한 건(agent_runs 포함). */
    public static long proposal(JdbcTemplate jdbc, long roomId) {
        long runId = jdbc.queryForObject("insert into agent_runs (room_id, trigger_kind, trigger_key, status, "
                + "visibility, checkpoint_thread_id, created_at, updated_at) values (?, 'HOURLY', gen_random_uuid()::text, 'SUCCEEDED', "
                + "'TEAM', 'seed', now(), now()) returning id", Long.class, roomId);
        return jdbc.queryForObject("insert into rule_proposals (room_id, source, agent_run_id, version, text, "
                + "options, content_hash, status, evidence_snapshot, created_at, updated_at) values (?, "
                + "'DATA_PATTERN', ?, 1, '규칙', '[\"찬성\",\"반대\"]'::jsonb, repeat('a', 64), 'REVIEW_PASSED', "
                + "'{}'::jsonb, now(), now()) returning id", Long.class, roomId, runId);
    }
}
