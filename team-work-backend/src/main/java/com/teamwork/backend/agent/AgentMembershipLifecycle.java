package com.teamwork.backend.agent;

import com.teamwork.backend.team.TeamMemberLeft;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Revokes resumable work, not the departed member's submitted project history. */
@Component
final class AgentMembershipLifecycle {
    private final JdbcTemplate db;

    AgentMembershipLifecycle(JdbcTemplate db) {
        this.db = db;
    }

    @EventListener
    void onLeave(TeamMemberLeft event) {
        db.update("""
                UPDATE agent_run SET revoked_at=CURRENT_TIMESTAMP(6)
                WHERE team_id=? AND actor_id=? AND revoked_at IS NULL
                  AND status IN ('PROCESSING','QUESTION','RETRY')
                """, event.teamId(), event.accountId());
        db.update("""
                UPDATE agent_conversation SET latest_run_id=NULL
                WHERE team_id=? AND actor_id=?
                """, event.teamId(), event.accountId());
        db.update("""
                UPDATE agent_draft SET revoked_at=CURRENT_TIMESTAMP(6),updated_at=updated_at
                WHERE team_id=? AND actor_id=? AND revoked_at IS NULL AND status<>'SUBMITTED'
                """, event.teamId(), event.accountId());
        db.update("""
                UPDATE agent_batch SET revoked_at=CURRENT_TIMESTAMP(6),updated_at=updated_at
                WHERE team_id=? AND actor_id=? AND revoked_at IS NULL AND project_id IS NULL
                """, event.teamId(), event.accountId());
    }
}
