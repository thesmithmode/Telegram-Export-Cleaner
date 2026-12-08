--liquibase formatted sql

--changeset app:export-links-user
ALTER TABLE bot_users ADD COLUMN preserve_links BOOLEAN NOT NULL DEFAULT FALSE;

--rollback ALTER TABLE bot_users DROP COLUMN preserve_links;

--changeset app:export-links-subscription
ALTER TABLE chat_subscriptions ADD COLUMN preserve_links BOOLEAN NOT NULL DEFAULT FALSE;

--rollback ALTER TABLE chat_subscriptions DROP COLUMN preserve_links;
