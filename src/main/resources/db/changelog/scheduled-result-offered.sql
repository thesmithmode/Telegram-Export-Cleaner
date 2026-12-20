--liquibase formatted sql

--changeset app:scheduled-result-offered
-- Existing results may already have been sent to the worker.
ALTER TABLE scheduled_results ADD COLUMN offered INTEGER NOT NULL DEFAULT 1;
--rollback ALTER TABLE scheduled_results DROP COLUMN offered;
