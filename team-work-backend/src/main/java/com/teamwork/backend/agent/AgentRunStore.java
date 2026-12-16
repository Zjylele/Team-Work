package com.teamwork.backend.agent;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

@Repository
class AgentRunStore {
    private final JdbcTemplate db;

    AgentRunStore(JdbcTemplate db) {
        this.db = db;
    }

    UUID lockScope(Scope scope) {
        db.update("""
                INSERT INTO agent_conversation (team_id, actor_id, page_project_id)
                VALUES (?, ?, ?) ON DUPLICATE KEY UPDATE updated_at = CURRENT_TIMESTAMP(6)
                """, scope.team(), scope.actor(), scope.page());
        String id = db.queryForObject("""
                SELECT latest_run_id FROM agent_conversation
                WHERE team_id=? AND actor_id=? AND page_project_id=? FOR UPDATE
                """, String.class, scope.team(), scope.actor(), scope.page());
        return id == null ? null : UUID.fromString(id);
    }

    void setLatest(Scope scope, UUID id) {
        db.update("""
                UPDATE agent_conversation SET latest_run_id=?, updated_at=CURRENT_TIMESTAMP(6)
                WHERE team_id=? AND actor_id=? AND page_project_id=?
                """, id.toString(), scope.team(), scope.actor(), scope.page());
    }

    Run find(Scope scope, UUID id) {
        return db.query("""
                SELECT * FROM agent_run WHERE team_id=? AND actor_id=? AND request_id=? AND revoked_at IS NULL
                """, (rs, row) -> new Run(rs.getLong("page_project_id"), rs.getString("request_hash"),
                rs.getObject("reference_date", LocalDate.class), rs.getString("attempt"), rs.getString("status"),
                rs.getString("pending_json"), rs.getString("result_json"), rs.getTimestamp("updated_at").toInstant()),
                scope.team(), scope.actor(), id.toString()).stream().findFirst().orElse(null);
    }

    void insert(Scope scope, UUID id, String hash, UUID previous, LocalDate date, String attempt) {
        db.update("""
                INSERT INTO agent_run
                    (team_id, actor_id, request_id, page_project_id, request_hash, previous_run_id,
                     reference_date, attempt, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'PROCESSING')
                """, scope.team(), scope.actor(), id.toString(), scope.page(), hash,
                previous == null ? null : previous.toString(), date, attempt);
    }

    void update(Scope scope, UUID id, String attempt, String status, String pending, String result) {
        db.update("""
                UPDATE agent_run SET attempt=?, status=?, pending_json=?, result_json=?, updated_at=CURRENT_TIMESTAMP(6)
                WHERE team_id=? AND actor_id=? AND request_id=? AND page_project_id=? AND revoked_at IS NULL
                """, attempt, status, pending, result, scope.team(), scope.actor(), id.toString(), scope.page());
    }

    record Scope(long team, long actor, long page) {}

    record Run(long page, String hash, LocalDate date, String attempt, String status, String pending,
               String result, Instant updatedAt) {}
}
