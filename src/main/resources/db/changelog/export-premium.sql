--liquibase formatted sql

--changeset app:export-premium
CREATE TABLE export_premium (
    owner INTEGER PRIMARY KEY CHECK (owner > 0),
    granted_at INTEGER NOT NULL DEFAULT (unixepoch()),
    actor TEXT NOT NULL
);
--rollback DROP TABLE export_premium;
