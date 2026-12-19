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

--changeset app:recap-owner-refunds
CREATE TABLE recap_refund_approvals (
    charge TEXT PRIMARY KEY NOT NULL,
    owner INTEGER NOT NULL,
    price INTEGER NOT NULL,
    payload TEXT NOT NULL,
    kind TEXT NOT NULL,
    actor TEXT NOT NULL,
    approved_at INTEGER NOT NULL DEFAULT (unixepoch()),
    retry_after INTEGER NOT NULL DEFAULT 0,
    attempts INTEGER NOT NULL DEFAULT 0
);
CREATE VIEW recap_refundable AS
SELECT charge,owner,price,created,id AS payload,
       CASE WHEN plan_id IS NULL THEN 'legacy' ELSE 'subscription' END AS kind
FROM recap_orders WHERE charge IS NOT NULL AND refunded=0
UNION ALL
SELECT a.charge,a.owner,a.price,c.created,a.payload,'upgrade'
FROM recap_adjustments a LEFT JOIN recap_checkouts c ON c.payload=a.payload WHERE a.refunded=0
UNION ALL
SELECT p.charge,p.owner,p.price,p.created,p.payload,'review' FROM recap_payment_review p
WHERE NOT EXISTS (SELECT 1 FROM recap_refunds r WHERE r.charge=p.charge)
  AND NOT EXISTS (SELECT 1 FROM recap_orders o WHERE o.charge=p.charge)
  AND NOT EXISTS (SELECT 1 FROM recap_adjustments a WHERE a.charge=p.charge);
--rollback DROP VIEW recap_refundable;
--rollback DROP TABLE recap_refund_approvals;

--changeset app:temporary-premium
-- Existing token-only grants keep their original scope.
ALTER TABLE recap_grants ADD COLUMN full_history INTEGER NOT NULL DEFAULT 0 CHECK(full_history IN (0,1));
--rollback ALTER TABLE recap_grants DROP COLUMN full_history;

--changeset app:recap-revoked-holds
ALTER TABLE recap_job_allocations ADD COLUMN revoked INTEGER NOT NULL DEFAULT 0 CHECK(revoked BETWEEN 0 AND points);
--rollback ALTER TABLE recap_job_allocations DROP COLUMN revoked;

--changeset app:recap-due-work-indexes
CREATE INDEX recap_checkouts_retry_due ON recap_checkouts(cancel_retry_at,payload)
    WHERE cancel_retry_at IS NOT NULL;
CREATE INDEX recap_recurring_invite_due ON recap_recurring(expires,owner)
    WHERE cancelled=1 AND pending_plan IS NOT NULL;
--rollback DROP INDEX recap_recurring_invite_due;
--rollback DROP INDEX recap_checkouts_retry_due;

--changeset app:recap-freeze-pending-quota
-- Older releases resolved personal allowances at settlement. Freeze open approvals once.
UPDATE recap_checkouts AS c SET quota_delta = o.quota - c.quota
FROM recap_overrides AS o
WHERE c.owner=o.owner AND c.plan_id=o.plan_id AND c.purpose='subscription'
  AND c.pre_checkout IS NOT NULL AND c.first_charge IS NULL AND c.quota_delta=0
  AND o.quota<>c.quota;
