CREATE TABLE agent_draft (
    id CHAR(36) PRIMARY KEY,
    team_id BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    version INT NOT NULL,
    status VARCHAR(20) NOT NULL,
    material MEDIUMTEXT,
    synthetic BOOLEAN NOT NULL,
    external_model BOOLEAN NOT NULL,
    data_json MEDIUMTEXT NOT NULL,
    preview_json MEDIUMTEXT NOT NULL,
    template_json TEXT,
    preview_date DATE NOT NULL,
    receipt_json TEXT,
    message VARCHAR(512) NOT NULL DEFAULT '',
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    expires_at DATETIME NOT NULL,
    INDEX draft_owner(team_id, actor_id, updated_at),
    INDEX draft_expiry(expires_at)
);
CREATE TABLE agent_confirmation (
    team_id BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    request_id CHAR(36) NOT NULL,
    draft_id CHAR(36) NOT NULL,
    version INT NOT NULL,
    PRIMARY KEY(team_id,actor_id,request_id),
    FOREIGN KEY(draft_id) REFERENCES agent_draft(id) ON DELETE CASCADE
);
