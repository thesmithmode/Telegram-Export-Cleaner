--liquibase formatted sql

--changeset app:bot-user-profile-seen
-- Existing activity timestamps do not establish when a profile was observed.
ALTER TABLE bot_users ADD COLUMN profile_seen_at TEXT;
--rollback ALTER TABLE bot_users DROP COLUMN profile_seen_at;
