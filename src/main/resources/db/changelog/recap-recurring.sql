--liquibase formatted sql

--changeset app:recap-recurring
ALTER TABLE recap_orders ADD COLUMN plan_id TEXT;
ALTER TABLE recap_orders ADD COLUMN plan_price INTEGER;
ALTER TABLE recap_orders ADD COLUMN plan_quota INTEGER;
CREATE TABLE recap_recurring (
    owner INTEGER PRIMARY KEY,
    plan_id TEXT NOT NULL,
    charge TEXT NOT NULL,
    expires INTEGER NOT NULL,
    cancelled INTEGER NOT NULL DEFAULT 0,
    pending_plan TEXT,
    revision INTEGER NOT NULL DEFAULT 1,
    updated INTEGER NOT NULL DEFAULT(unixepoch()),
    notice_after INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE recap_checkouts (
    payload TEXT PRIMARY KEY,
    owner INTEGER NOT NULL,
    plan_id TEXT NOT NULL,
    price INTEGER NOT NULL,
    quota INTEGER NOT NULL,
    revision INTEGER NOT NULL,
    created INTEGER NOT NULL DEFAULT(unixepoch()),
    purpose TEXT NOT NULL DEFAULT 'subscription',
    pre_checkout TEXT,
    reserved_until INTEGER,
    first_charge TEXT UNIQUE,
    order_id TEXT,
    quota_delta INTEGER NOT NULL DEFAULT 0,
    period_seconds INTEGER NOT NULL DEFAULT 0,
    plan_price INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX recap_checkouts_owner ON recap_checkouts(owner,reserved_until);
CREATE TABLE recap_adjustments (
    charge TEXT PRIMARY KEY,
    payload TEXT NOT NULL UNIQUE,
    owner INTEGER NOT NULL,
    order_id TEXT NOT NULL,
    price INTEGER NOT NULL,
    quota_delta INTEGER NOT NULL,
    remaining_delta INTEGER NOT NULL,
    old_plan_id TEXT NOT NULL,
    old_plan_price INTEGER NOT NULL,
    old_plan_quota INTEGER NOT NULL,
    plan_id TEXT NOT NULL,
    expires INTEGER NOT NULL,
    refunded INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE recap_refunds (
    charge TEXT PRIMARY KEY,
    owner INTEGER NOT NULL,
    payload TEXT NOT NULL,
    price INTEGER NOT NULL,
    created INTEGER NOT NULL DEFAULT(unixepoch())
);
CREATE TABLE recap_grants (
    id TEXT PRIMARY KEY,
    owner INTEGER NOT NULL,
    expires INTEGER NOT NULL,
    quota INTEGER NOT NULL,
    remaining INTEGER NOT NULL,
    plan_id TEXT NOT NULL,
    revoked INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX recap_grants_owner ON recap_grants(owner,expires) WHERE revoked=0;
--rollback DROP INDEX recap_grants_owner;
--rollback DROP TABLE recap_grants;
--rollback DROP TABLE recap_refunds;
--rollback DROP TABLE recap_adjustments;
--rollback DROP TABLE recap_checkouts;
--rollback DROP TABLE recap_recurring;
--rollback ALTER TABLE recap_orders DROP COLUMN plan_quota;
--rollback ALTER TABLE recap_orders DROP COLUMN plan_price;
--rollback ALTER TABLE recap_orders DROP COLUMN plan_id;

--changeset app:recap-payment-review
CREATE TABLE recap_payment_review (
    charge TEXT PRIMARY KEY,
    owner INTEGER NOT NULL,
    payload TEXT NOT NULL,
    price INTEGER NOT NULL,
    created INTEGER NOT NULL DEFAULT(unixepoch()),
    retry_after INTEGER,
    attempts INTEGER NOT NULL DEFAULT 0
);
--rollback DROP TABLE recap_payment_review;


--changeset app:recap-stop-upgraded-renewal
ALTER TABLE recap_checkouts ADD COLUMN stop_after INTEGER;
ALTER TABLE recap_checkouts ADD COLUMN cancel_retry_at INTEGER;
--rollback ALTER TABLE recap_checkouts DROP COLUMN cancel_retry_at;
--rollback ALTER TABLE recap_checkouts DROP COLUMN stop_after;

--changeset app:recap-job-allocations
CREATE TABLE recap_job_allocations (
    job_id TEXT NOT NULL,
    order_id TEXT NOT NULL,
    points INTEGER NOT NULL CHECK(points > 0),
    PRIMARY KEY(job_id, order_id)
);
CREATE INDEX recap_job_allocations_order ON recap_job_allocations(order_id);
--rollback DROP INDEX recap_job_allocations_order;
--rollback DROP TABLE recap_job_allocations;

--changeset app:recap-full-upgrades
ALTER TABLE recap_checkouts ADD COLUMN replaces_charge TEXT;
ALTER TABLE recap_orders ADD COLUMN contract_charge TEXT;
--rollback ALTER TABLE recap_orders DROP COLUMN contract_charge;
--rollback ALTER TABLE recap_checkouts DROP COLUMN replaces_charge;
