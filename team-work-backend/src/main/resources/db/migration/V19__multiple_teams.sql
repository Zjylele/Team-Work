-- Keep the original creator for history, separately from the current team owner.
ALTER TABLE team ADD COLUMN owner_id BIGINT NULL;
UPDATE team SET owner_id = created_by;
ALTER TABLE team
    MODIFY COLUMN owner_id BIGINT NOT NULL,
    ADD CONSTRAINT fk_team_owner FOREIGN KEY (owner_id) REFERENCES account(id),
    DROP INDEX uk_team_single_row,
    DROP COLUMN single_row;
-- uk_team_member_account and uk_team_invite_code remain global.
