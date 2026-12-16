CREATE TABLE agent_model_settings (
    team_id BIGINT PRIMARY KEY,
    enabled BOOLEAN NOT NULL,
    draft_approved BOOLEAN NOT NULL,
    draft_external BOOLEAN NOT NULL,
    FOREIGN KEY (team_id) REFERENCES team(id) ON DELETE CASCADE
);

CREATE TABLE agent_model_provider (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    team_id BIGINT NOT NULL,
    name VARCHAR(100) NOT NULL,
    protocol VARCHAR(16) NOT NULL,
    base_url VARCHAR(1024) NOT NULL,
    model VARCHAR(255) NOT NULL,
    timeout_seconds INT NOT NULL,
    enabled BOOLEAN NOT NULL,
    encrypted_key VARCHAR(8192),
    UNIQUE KEY uk_agent_model_provider_team (team_id, id),
    FOREIGN KEY (team_id) REFERENCES team(id) ON DELETE CASCADE
);

CREATE TABLE agent_model_binding (
    team_id BIGINT NOT NULL,
    scene VARCHAR(16) NOT NULL,
    provider_id BIGINT NOT NULL,
    model VARCHAR(255) NOT NULL,
    PRIMARY KEY (team_id, scene),
    FOREIGN KEY (team_id, provider_id) REFERENCES agent_model_provider(team_id, id) ON DELETE CASCADE
);

CREATE TABLE agent_model_call (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    team_id BIGINT NOT NULL,
    account_id BIGINT NOT NULL,
    scene VARCHAR(16) NOT NULL,
    model VARCHAR(255) NOT NULL,
    success BOOLEAN NOT NULL,
    latency_ms BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY ix_agent_model_call_team (team_id, id),
    KEY ix_agent_model_call_account (team_id, account_id, id),
    FOREIGN KEY (team_id) REFERENCES team(id) ON DELETE CASCADE,
    FOREIGN KEY (account_id) REFERENCES account(id) ON DELETE CASCADE
);
