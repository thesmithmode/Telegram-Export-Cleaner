--liquibase formatted sql

--changeset app:scheduled-result-retry
ALTER TABLE scheduled_results ADD COLUMN retry_id TEXT;
--rollback ALTER TABLE scheduled_results DROP COLUMN retry_id;

--changeset app:scheduled-terminal
CREATE TABLE scheduled_terminal (owner INTEGER NOT NULL, task TEXT NOT NULL, schedule_id INTEGER NOT NULL, status TEXT NOT NULL CHECK(status IN ('file_only','cancelled')), PRIMARY KEY(owner, task));
--rollback DROP TABLE scheduled_terminal;

--changeset app:scheduled-result-created-at
ALTER TABLE scheduled_results ADD COLUMN created_at INTEGER;
--rollback ALTER TABLE scheduled_results DROP COLUMN created_at;
