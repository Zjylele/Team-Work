ALTER TABLE agent_draft ADD COLUMN content_until DATETIME NULL;
UPDATE agent_draft SET content_until = CASE WHEN status='SUBMITTED'
    THEN LEAST(expires_at, DATE_ADD(updated_at, INTERVAL 7 DAY)) ELSE expires_at END;
