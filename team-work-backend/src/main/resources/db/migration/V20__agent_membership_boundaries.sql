-- Keep the original deployment's opt-in configuration on its pre-existing team only.
-- There cannot have been more than one team before this upgrade.
ALTER TABLE team ADD COLUMN legacy_agent_defaults BOOLEAN NOT NULL DEFAULT FALSE;
UPDATE team SET legacy_agent_defaults=TRUE;

-- Revocation keeps records and original retention, while disabling work from a departed membership.
ALTER TABLE agent_run ADD COLUMN revoked_at TIMESTAMP(6) NULL;
ALTER TABLE agent_draft ADD COLUMN revoked_at TIMESTAMP(6) NULL;
ALTER TABLE agent_batch ADD COLUMN revoked_at TIMESTAMP(6) NULL;
