package com.teamwork.backend.team;

import com.teamwork.backend.common.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Project and workflow obligations that must change atomically with a team role or membership. */
@Component
class TeamHandover {
    private final JdbcTemplate db;

    TeamHandover(JdbcTemplate db) {
        this.db = db;
    }

    boolean lockOwnedProjects(long teamId, long previous) {
        // Freeze this owner's projects before checking permission and changing ownership.
        return !db.queryForList(
                "SELECT id FROM project WHERE team_id=? AND owner_id=? ORDER BY id FOR UPDATE",
                Long.class, teamId, previous).isEmpty();
    }

    void transferProjects(long teamId, long previous, long successor) {
        if (exists("""
                SELECT EXISTS (
                    SELECT 1 FROM project p
                    WHERE p.team_id=? AND p.owner_id=? AND p.visibility='PRIVATE'
                      AND NOT EXISTS (SELECT 1 FROM project_member m WHERE m.project_id=p.id AND m.account_id=?)
                )
                """, teamId, previous, successor)) {
            throw new ApiException(409, "请先把接任人加入你名下的所有私有项目，再转让队长");
        }

        // Owners do not appear in project_member. Preserve the old owner's private access
        // as a regular project member until they choose to leave the team.
        db.update("""
                INSERT INTO project_member(project_id, account_id, role)
                SELECT p.id, ?, 'MEMBER' FROM project p
                WHERE p.team_id=? AND p.owner_id=? AND p.visibility='PRIVATE'
                ON DUPLICATE KEY UPDATE role='MEMBER'
                """, previous, teamId, previous);
        db.update("""
                DELETE m FROM project_member m JOIN project p ON p.id=m.project_id
                WHERE p.team_id=? AND p.owner_id=? AND m.account_id=?
                """, teamId, previous, successor);
        db.update("UPDATE project SET owner_id=? WHERE team_id=? AND owner_id=?", successor, teamId, previous);
    }

    void releaseMember(long teamId, long accountId) {
        if (exists("SELECT EXISTS (SELECT 1 FROM project WHERE team_id=? AND owner_id=?)", teamId, accountId)) {
            throw new ApiException(409, "请先交接你负责的项目，再退出团队");
        }
        if (exists("""
                SELECT EXISTS (
                    SELECT 1 FROM task t JOIN project p ON p.id=t.project_id
                    WHERE p.team_id=? AND t.assignee_id=? AND t.status<>'DONE'
                )
                """, teamId, accountId)) {
            throw new ApiException(409, "你还有未完成的任务，请先完成或请队长改派后再退出团队");
        }
        if (exists("""
                SELECT EXISTS (
                    SELECT 1 FROM approval_instance a JOIN task t ON t.id=a.task_id
                    JOIN project p ON p.id=t.project_id
                    WHERE p.team_id=? AND a.approver_id=?
                      AND NOT EXISTS (SELECT 1 FROM approval_decision d WHERE d.approval_id=a.id)
                )
                """, teamId, accountId)) {
            throw new ApiException(409, "你还有待处理的审批，请先处理或转交后再退出团队");
        }
        if (exists("""
                SELECT EXISTS (
                    SELECT 1 FROM project_workflow w JOIN project p ON p.id=w.project_id
                    WHERE p.team_id=? AND w.approver_id=?
                )
                """, teamId, accountId)) {
            throw new ApiException(409, "你仍是项目审批人，请先在项目工作流设置中更换审批人");
        }
        db.update("""
                DELETE m FROM project_member m JOIN project p ON p.id=m.project_id
                WHERE p.team_id=? AND m.account_id=?
                """, teamId, accountId);
    }

    private boolean exists(String sql, Object... args) {
        return Boolean.TRUE.equals(db.queryForObject(sql, Boolean.class, args));
    }
}
