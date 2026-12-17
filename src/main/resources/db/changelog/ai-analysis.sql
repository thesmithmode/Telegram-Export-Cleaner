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

--changeset tcleaner:ai-recap-connections
CREATE TABLE ai_recap_connections (
    owner INTEGER NOT NULL,
    provider TEXT NOT NULL,
    revision TEXT NOT NULL,
    model_id TEXT NOT NULL,
    input_budget INTEGER NOT NULL,
    output_tokens INTEGER NOT NULL,
    PRIMARY KEY (owner, provider)
);
INSERT INTO ai_recap_connections(owner, provider, revision, model_id, input_budget, output_tokens)
SELECT p.owner, p.provider, p.revision, p.model_id, p.input_budget, p.output_tokens
FROM ai_recap_profiles p JOIN ai_credentials c
ON c.owner = p.owner AND c.provider = p.provider AND c.revision = p.revision;

--changeset tcleaner:ai-recap-recovery
CREATE TABLE ai_recap_recovery (
    id TEXT PRIMARY KEY,
    owner INTEGER NOT NULL,
    export_id TEXT NOT NULL,
    provider TEXT NOT NULL,
    revision TEXT NOT NULL,
    instruction BLOB NOT NULL,
    model_id TEXT NOT NULL,
    input_budget INTEGER NOT NULL,
    output_tokens INTEGER NOT NULL,
    disable_thinking INTEGER NOT NULL,
    retryable INTEGER NOT NULL,
    expires_at INTEGER NOT NULL
);
CREATE INDEX ai_recap_recovery_expiry ON ai_recap_recovery(expires_at);
CREATE UNIQUE INDEX ai_recap_recovery_export ON ai_recap_recovery(owner, export_id);

--changeset tcleaner:ai-shorter-export-source
CREATE TABLE ai_export_sources (
    id TEXT PRIMARY KEY,
    owner INTEGER NOT NULL,
    expires_at INTEGER NOT NULL,
    metadata BLOB NOT NULL
);
CREATE INDEX ai_export_sources_expiry ON ai_export_sources(expires_at);

--changeset tcleaner:ai-recap-delivery
ALTER TABLE ai_recap_recovery ADD COLUMN unsent BLOB;
CREATE TABLE ai_shorter_questions (
    id TEXT PRIMARY KEY,
    owner INTEGER NOT NULL,
    export_id TEXT NOT NULL,
    instruction BLOB NOT NULL,
    expires_at INTEGER NOT NULL
);
CREATE INDEX ai_shorter_questions_expiry ON ai_shorter_questions(expires_at);

--changeset tcleaner:ai-recap-effort
ALTER TABLE ai_recap_connections ADD COLUMN effort TEXT;
ALTER TABLE ai_recap_profiles ADD COLUMN effort TEXT;
ALTER TABLE ai_recap_recovery ADD COLUMN effort TEXT;
--rollback ALTER TABLE ai_recap_recovery DROP COLUMN effort;
--rollback ALTER TABLE ai_recap_profiles DROP COLUMN effort;
--rollback ALTER TABLE ai_recap_connections DROP COLUMN effort;

--changeset app:named-connections
-- Preserve revision and provider verbatim: both are authenticated by the existing ciphertext.
ALTER TABLE ai_credentials RENAME TO ai_credentials_old;
CREATE TABLE ai_credentials (
    owner INTEGER NOT NULL, provider TEXT NOT NULL, revision TEXT NOT NULL,
    verified INTEGER NOT NULL, secret BLOB NOT NULL, key_id TEXT NOT NULL,
    label TEXT NOT NULL DEFAULT '', PRIMARY KEY(owner, key_id), UNIQUE(owner, revision)
);
INSERT INTO ai_credentials(owner,provider,revision,verified,secret,key_id)
SELECT owner,provider,revision,verified,secret,revision FROM ai_credentials_old;
DROP TABLE ai_credentials_old;
ALTER TABLE ai_recap_connections RENAME TO ai_recap_connections_old;
CREATE TABLE ai_recap_connections (
    owner INTEGER NOT NULL, provider TEXT NOT NULL, revision TEXT NOT NULL, model_id TEXT NOT NULL,
    input_budget INTEGER NOT NULL, output_tokens INTEGER NOT NULL, effort TEXT, PRIMARY KEY(owner, revision)
);
INSERT INTO ai_recap_connections SELECT p.* FROM ai_recap_connections_old p JOIN ai_credentials c
  ON c.owner=p.owner AND c.provider=p.provider AND c.revision=p.revision;
DROP TABLE ai_recap_connections_old;

--changeset app:scheduled-recaps
CREATE TABLE ai_schedules (
    id INTEGER PRIMARY KEY REFERENCES chat_subscriptions(id) ON DELETE CASCADE,
    owner INTEGER NOT NULL, instruction BLOB, key_id TEXT, revision TEXT NOT NULL,
    enabled_at INTEGER NOT NULL, last_task TEXT
);

--changeset app:recap-answer-message
ALTER TABLE ai_exports ADD COLUMN answer_message_id INTEGER NOT NULL DEFAULT 0;
--rollback ALTER TABLE ai_exports DROP COLUMN answer_message_id;

--changeset app:recap-confirmation
ALTER TABLE ai_recap_recovery ADD COLUMN delivered INTEGER NOT NULL DEFAULT 0;
UPDATE ai_recap_recovery SET delivered=1 WHERE unsent IS NULL AND retryable=0
    AND export_id IN (SELECT id FROM ai_exports WHERE answer_message_id>0);
DROP INDEX ai_recap_recovery_export;
CREATE UNIQUE INDEX ai_recap_recovery_export ON ai_recap_recovery(owner, export_id, delivered);
CREATE TABLE ai_delivery_receipts (
    id TEXT PRIMARY KEY, owner INTEGER NOT NULL, remaining INTEGER NOT NULL,
    message_id INTEGER NOT NULL, obsolete INTEGER NOT NULL
);
CREATE TABLE ai_keyboard_cleanup (
    owner INTEGER NOT NULL, message_id INTEGER NOT NULL, expires INTEGER NOT NULL,
    PRIMARY KEY(owner, message_id)
);
--rollback DROP TABLE ai_keyboard_cleanup;
--rollback DROP TABLE ai_delivery_receipts;
--rollback DELETE FROM ai_recap_recovery WHERE delivered=1 AND export_id IN (SELECT export_id FROM ai_recap_recovery WHERE delivered=0);
--rollback DROP INDEX ai_recap_recovery_export;
--rollback ALTER TABLE ai_recap_recovery DROP COLUMN delivered;
--rollback CREATE UNIQUE INDEX ai_recap_recovery_export ON ai_recap_recovery(owner, export_id);
