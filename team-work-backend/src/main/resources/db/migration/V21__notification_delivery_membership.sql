-- Pending deliveries are bound to the membership active at enqueue, never a later team.
ALTER TABLE notification_webhook_delivery ADD COLUMN membership_id BIGINT NULL;
UPDATE notification_webhook_delivery d
JOIN team_member m ON m.account_id = d.account_id
SET d.membership_id = m.id
WHERE d.status = 'PENDING';
UPDATE notification_webhook_delivery SET status = 'CANCELLED'
WHERE status = 'PENDING' AND membership_id IS NULL;
CREATE INDEX idx_webhook_membership_status ON notification_webhook_delivery (membership_id, status);
