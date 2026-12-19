--liquibase formatted sql

--changeset app:bot-user-profile-seen
-- Existing activity timestamps do not establish when a profile was observed.
ALTER TABLE bot_users ADD COLUMN profile_seen_at TEXT;
--rollback ALTER TABLE bot_users DROP COLUMN profile_seen_at;

--changeset app:bot-user-display-name-seen
ALTER TABLE bot_users ADD COLUMN display_name_seen_at TEXT;
UPDATE bot_users SET display_name_seen_at=profile_seen_at
WHERE display_name IS NOT NULL AND profile_seen_at IS NOT NULL;
--rollback ALTER TABLE bot_users DROP COLUMN display_name_seen_at;
