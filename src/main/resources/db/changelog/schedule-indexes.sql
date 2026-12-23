--liquibase formatted sql

--changeset app:schedule-indexes
DROP INDEX uk_subscriptions_one_active_per_user;
CREATE INDEX idx_schedule_owner_status ON chat_subscriptions(bot_user_id,status,id);
