--liquibase formatted sql

--changeset app:subscription-dispatch-pending
-- Existing last_run_at values have no reliable enqueue history. Never replay them on upgrade.
ALTER TABLE chat_subscriptions ADD COLUMN dispatch_pending BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE chat_subscriptions ADD COLUMN dispatch_period_hours INTEGER;
ALTER TABLE chat_subscriptions ADD COLUMN dispatch_preserve_links BOOLEAN NOT NULL DEFAULT FALSE;

--rollback ALTER TABLE chat_subscriptions DROP COLUMN dispatch_preserve_links;
--rollback ALTER TABLE chat_subscriptions DROP COLUMN dispatch_period_hours;
--rollback ALTER TABLE chat_subscriptions DROP COLUMN dispatch_pending;

--changeset app:subscription-confirm-token
-- A NULL token with a pending prompt denotes a legacy Telegram button.
ALTER TABLE chat_subscriptions ADD COLUMN confirm_token TEXT;

--rollback ALTER TABLE chat_subscriptions DROP COLUMN confirm_token;

--changeset app:subscription-dispatch-from-at
-- NULL pending windows predate inclusive boundary tracking. Reconstruct them from the saved period.
ALTER TABLE chat_subscriptions ADD COLUMN dispatch_from_at TEXT;

--rollback ALTER TABLE chat_subscriptions DROP COLUMN dispatch_from_at;
