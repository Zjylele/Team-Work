CREATE TABLE agent_conversation (
    team_id BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    page_project_id BIGINT NOT NULL,
    latest_run_id CHAR(36),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (team_id, actor_id, page_project_id)
);

CREATE TABLE agent_run (
    team_id BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    request_id CHAR(36) NOT NULL,
    page_project_id BIGINT NOT NULL,
    request_hash CHAR(64) NOT NULL,
    previous_run_id CHAR(36),
    reference_date DATE NOT NULL,
    attempt CHAR(36) NOT NULL,
    status VARCHAR(16) NOT NULL,
    pending_json JSON,
    result_json JSON,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (team_id, actor_id, request_id),
    INDEX ix_agent_run_updated (updated_at)
);
