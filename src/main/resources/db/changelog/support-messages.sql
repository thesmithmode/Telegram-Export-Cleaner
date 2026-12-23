--liquibase formatted sql

--changeset app:support-messages
CREATE TABLE support_messages (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    request_id TEXT NOT NULL UNIQUE,
    owner INTEGER NOT NULL CHECK(owner > 0),
    source TEXT NOT NULL,
    report_id INTEGER,
    body TEXT NOT NULL,
    status TEXT NOT NULL,
    created INTEGER NOT NULL DEFAULT (unixepoch())
);
CREATE INDEX idx_support_owner ON support_messages(owner, id);
--rollback DROP TABLE support_messages;

--changeset app:support-prompts
CREATE TABLE support_prompts (
    actor INTEGER NOT NULL,
    token TEXT NOT NULL,
    owner INTEGER NOT NULL CHECK(owner > 0),
    report_id INTEGER,
    body TEXT,
    expires INTEGER NOT NULL DEFAULT (unixepoch() + 1200),
    PRIMARY KEY(actor, token)
);
CREATE INDEX idx_support_expires ON support_prompts(expires);
--rollback DROP TABLE support_prompts;
