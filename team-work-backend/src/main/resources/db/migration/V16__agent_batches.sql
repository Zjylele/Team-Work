CREATE TABLE agent_batch (
    id CHAR(36) PRIMARY KEY,
    team_id BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    version INT NOT NULL,
    snapshot MEDIUMTEXT NOT NULL,
    project_id BIGINT,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    expires_at DATETIME NOT NULL,
    INDEX batch_owner(team_id,actor_id,updated_at),
    INDEX batch_expiry(expires_at)
);
