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

--changeset tcleaner:ai-analysis-offers
CREATE TABLE ai_export_offers (
    id TEXT PRIMARY KEY,
    owner INTEGER NOT NULL,
    message_id INTEGER NOT NULL,
    byte_count INTEGER NOT NULL,
    expires_at INTEGER NOT NULL
);
CREATE INDEX ai_export_offers_expiry ON ai_export_offers(expires_at);

--changeset tcleaner:ai-recap-profile
CREATE TABLE ai_recap_profiles (
    owner INTEGER PRIMARY KEY,
    provider TEXT NOT NULL,
    revision TEXT NOT NULL,
    model_id TEXT NOT NULL,
    input_budget INTEGER NOT NULL
);

--changeset tcleaner:ai-recap-output-limit
ALTER TABLE ai_recap_profiles ADD COLUMN output_tokens INTEGER NOT NULL DEFAULT 0;
