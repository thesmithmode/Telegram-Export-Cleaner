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

--changeset app:chat-title-seen
ALTER TABLE chats ADD COLUMN title_seen_at TEXT;
-- Preserve the previous cutoff for known titles at upgrade. Future activity
-- without a title must not advance this timestamp.
UPDATE chats SET title_seen_at=last_seen WHERE trim(chat_title) <> '';
--rollback ALTER TABLE chats DROP COLUMN title_seen_at;
