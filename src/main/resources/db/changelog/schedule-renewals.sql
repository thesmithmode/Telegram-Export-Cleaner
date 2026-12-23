--liquibase formatted sql

--changeset app:schedule-renewals
ALTER TABLE chat_subscriptions ADD COLUMN limit_pause_order TEXT;
CREATE INDEX idx_schedule_renewal ON chat_subscriptions(limit_pause_order) WHERE limit_pause_order IS NOT NULL;
--rollback DROP INDEX idx_schedule_renewal;
--rollback ALTER TABLE chat_subscriptions DROP COLUMN limit_pause_order;
