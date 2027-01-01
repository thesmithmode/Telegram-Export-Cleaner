--liquibase formatted sql

--changeset app:scheduled-terminal-recap
ALTER TABLE scheduled_terminal ADD COLUMN recap_unavailable INTEGER NOT NULL DEFAULT 0;
--rollback ALTER TABLE scheduled_terminal DROP COLUMN recap_unavailable;
