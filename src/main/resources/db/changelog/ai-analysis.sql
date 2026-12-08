--liquibase formatted sql
--changeset tcleaner:ai-analysis-1
CREATE TABLE ai_credentials (
    owner INTEGER NOT NULL,
    provider TEXT NOT NULL,
    revision TEXT NOT NULL,
    verified INTEGER NOT NULL,
    secret BLOB NOT NULL,
    PRIMARY KEY (owner, provider)
);
CREATE TABLE ai_exports (
    id TEXT PRIMARY KEY,
    owner INTEGER NOT NULL,
    expires_at INTEGER NOT NULL,
    byte_count INTEGER NOT NULL,
    content BLOB NOT NULL
);
CREATE INDEX ai_exports_expiry ON ai_exports(expires_at);
