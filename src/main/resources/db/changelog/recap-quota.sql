--liquibase formatted sql

--changeset app:recap-quota
CREATE TABLE recap_plans (
    id TEXT PRIMARY KEY, price INTEGER NOT NULL CHECK(price BETWEEN 0 AND 10000),
    quota INTEGER NOT NULL CHECK(quota > 0), enabled INTEGER NOT NULL DEFAULT 1,
    revision INTEGER NOT NULL DEFAULT 1
);
INSERT INTO recap_plans(id,price,quota) VALUES
    ('free',0,10),('start',100,100),('plus',300,320),('pro',1000,1100),('max',5000,5500);
CREATE TABLE recap_free (
    owner INTEGER PRIMARY KEY, expires INTEGER NOT NULL DEFAULT 0,
    quota INTEGER NOT NULL, remaining INTEGER NOT NULL CHECK(remaining >= 0)
);
CREATE TABLE recap_overrides (
    owner INTEGER NOT NULL, plan_id TEXT NOT NULL, quota INTEGER NOT NULL CHECK(quota >= 0),
    PRIMARY KEY(owner,plan_id)
);
CREATE TABLE recap_usage (
    id INTEGER PRIMARY KEY, owner INTEGER NOT NULL, created INTEGER NOT NULL DEFAULT(unixepoch()),
    kind TEXT NOT NULL, plan_id TEXT NOT NULL, delta INTEGER NOT NULL,
    bytes INTEGER NOT NULL DEFAULT 0, tokens INTEGER NOT NULL DEFAULT 0,
    cached INTEGER NOT NULL DEFAULT 0, output INTEGER NOT NULL DEFAULT 0,
    actor TEXT NOT NULL DEFAULT 'bot', reason TEXT NOT NULL DEFAULT ''
);
CREATE INDEX recap_usage_owner ON recap_usage(owner,created);
CREATE TABLE recap_jobs (
    owner INTEGER PRIMARY KEY, order_id TEXT NOT NULL, cost INTEGER NOT NULL DEFAULT 0,
    id TEXT UNIQUE NOT NULL, export_id TEXT NOT NULL, created INTEGER NOT NULL DEFAULT(unixepoch()),
    stage TEXT NOT NULL DEFAULT 'queued', question INTEGER NOT NULL, bonus INTEGER NOT NULL,
    ceiling INTEGER NOT NULL, plan_id TEXT NOT NULL, bytes INTEGER NOT NULL,
    period INTEGER NOT NULL, screen INTEGER NOT NULL,
    tokens INTEGER, cached INTEGER, output INTEGER
);
CREATE TABLE recap_bonus (
    owner INTEGER NOT NULL, export_id TEXT NOT NULL, expires INTEGER NOT NULL, remaining INTEGER NOT NULL,
    PRIMARY KEY(owner,export_id)
);
--rollback DROP TABLE recap_bonus;
--rollback DROP TABLE recap_jobs;
--rollback DROP TABLE recap_usage;
--rollback DROP TABLE recap_overrides;
--rollback DROP TABLE recap_free;
--rollback DROP TABLE recap_plans;

--changeset app:recap-job-schedule
ALTER TABLE recap_jobs ADD COLUMN schedule_revision TEXT;
ALTER TABLE recap_jobs ADD COLUMN schedule_run INTEGER;
--rollback ALTER TABLE recap_jobs DROP COLUMN schedule_run;
--rollback ALTER TABLE recap_jobs DROP COLUMN schedule_revision;

--changeset app:recap-job-followup
ALTER TABLE recap_jobs ADD COLUMN followup INTEGER NOT NULL DEFAULT 0;
--rollback ALTER TABLE recap_jobs DROP COLUMN followup;
