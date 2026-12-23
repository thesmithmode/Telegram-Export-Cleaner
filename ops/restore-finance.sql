-- Offline only. Attach the financial snapshot as finance to a disposable
-- copy of a migrated dashboard database. Run with sqlite3 -bail.
BEGIN IMMEDIATE;
DELETE FROM main.export_premium;
-- Before god_mode existed, every lifetime premium implied God mode.
INSERT INTO main.export_premium (owner, granted_at, actor, god_mode, history_access)
SELECT owner, granted_at, actor, god_mode, history_access FROM finance.export_premium
NATURAL LEFT JOIN (SELECT 1 AS god_mode, 1 AS history_access);
DELETE FROM main.recap_adjustments;
INSERT INTO main.recap_adjustments (charge, payload, owner, order_id, price, quota_delta, remaining_delta, old_plan_id, old_plan_price, old_plan_quota, plan_id, expires, refunded, old_schedule_limit)
SELECT charge, payload, owner, order_id, price, quota_delta, remaining_delta, old_plan_id, old_plan_price, old_plan_quota, plan_id, expires, refunded, COALESCE(old_schedule_limit, CASE old_plan_id WHEN 'start' THEN 5 WHEN 'plus' THEN 20 WHEN 'pro' THEN 50 WHEN 'max' THEN 100 ELSE 1 END) FROM finance.recap_adjustments
NATURAL LEFT JOIN (SELECT NULL AS old_schedule_limit);
DELETE FROM main.recap_bonus;
INSERT INTO main.recap_bonus (owner, export_id, expires, remaining)
SELECT owner, export_id, expires, remaining FROM finance.recap_bonus;
DELETE FROM main.recap_checkouts;
INSERT INTO main.recap_checkouts (payload, owner, plan_id, price, quota, revision, created, purpose, pre_checkout, reserved_until, first_charge, order_id, quota_delta, period_seconds, plan_price, stop_after, cancel_retry_at, replaces_charge, schedule_limit)
SELECT payload, owner, plan_id, price, quota, revision, created, purpose, pre_checkout, reserved_until, first_charge, order_id, quota_delta, period_seconds, plan_price, stop_after, cancel_retry_at, replaces_charge, COALESCE(schedule_limit, CASE plan_id WHEN 'start' THEN 5 WHEN 'plus' THEN 20 WHEN 'pro' THEN 50 WHEN 'max' THEN 100 ELSE 1 END) FROM finance.recap_checkouts
NATURAL LEFT JOIN (SELECT NULL AS schedule_limit);
DELETE FROM main.recap_free;
INSERT INTO main.recap_free (owner, expires, quota, remaining)
SELECT owner, expires, quota, remaining FROM finance.recap_free;
DELETE FROM main.recap_free_day;
INSERT INTO main.recap_free_day (owner, day, used)
SELECT owner, day, used FROM finance.recap_free_day;
DELETE FROM main.recap_compensation_awards;
DELETE FROM main.recap_compensation_incidents;
DELETE FROM main.recap_grants;
-- Supply missing columns in older snapshots. A shared column in a
-- NATURAL LEFT JOIN keeps the value from the snapshot, including NULL.
INSERT INTO main.recap_grants (id, owner, expires, quota, remaining, plan_id, revoked, full_history)
SELECT id, owner, expires, quota, remaining, plan_id, revoked, full_history FROM finance.recap_grants
NATURAL LEFT JOIN (SELECT 0 AS full_history);
INSERT INTO main.recap_compensation_incidents (id, starts, ends, actor, created)
SELECT id, starts, ends, actor, created FROM finance.recap_compensation_incidents;
INSERT INTO main.recap_compensation_awards (incident_id, owner, grant_id, amount, created)
SELECT incident_id, owner, grant_id, amount, created FROM finance.recap_compensation_awards;
DELETE FROM main.recap_job_allocations;
INSERT INTO main.recap_job_allocations (job_id, order_id, points, revoked)
SELECT job_id, order_id, points, revoked FROM finance.recap_job_allocations
NATURAL LEFT JOIN (SELECT 0 AS revoked);
DELETE FROM main.recap_jobs;
INSERT INTO main.recap_jobs (owner, order_id, cost, id, export_id, created, stage, question, bonus, ceiling, plan_id, bytes, period, screen, tokens, cached, output, schedule_revision, schedule_run, followup)
SELECT owner, order_id, cost, id, export_id, created, stage, question, bonus, ceiling, plan_id, bytes, period, screen, tokens, cached, output, schedule_revision, schedule_run, followup
FROM finance.recap_jobs
NATURAL LEFT JOIN (SELECT NULL AS schedule_revision, NULL AS schedule_run)
NATURAL LEFT JOIN (SELECT 0 AS followup);
DELETE FROM main.recap_orders;
INSERT INTO main.recap_orders (id, owner, price, quota, max_bytes, created, checkout, reserved_until, charge, expires, remaining, reminder, refunded, admin_ref, paid_day, paid_today, compensations, plan_id, plan_price, plan_quota, contract_charge, schedule_limit)
SELECT id, owner, price, quota, max_bytes, created, checkout, reserved_until, charge, expires, remaining, reminder, refunded, admin_ref, paid_day, paid_today, compensations, plan_id, plan_price, plan_quota, contract_charge, COALESCE(schedule_limit, CASE plan_id WHEN 'start' THEN 5 WHEN 'plus' THEN 20 WHEN 'pro' THEN 50 WHEN 'max' THEN 100 ELSE 1 END) FROM finance.recap_orders
NATURAL LEFT JOIN (SELECT NULL AS schedule_limit);
DELETE FROM main.recap_overrides;
INSERT INTO main.recap_overrides (owner, plan_id, quota)
SELECT owner, plan_id, quota FROM finance.recap_overrides;
-- Mirror recap-freeze-pending-quota only for legacy snapshots. Later approvals
-- may intentionally have a zero delta even if the override has since changed.
UPDATE main.recap_checkouts AS c SET quota_delta = o.quota - c.quota
FROM main.recap_overrides AS o
WHERE NOT EXISTS (SELECT 1 FROM pragma_table_info('recap_job_allocations','finance') WHERE name='revoked')
  AND c.owner=o.owner AND c.plan_id=o.plan_id AND c.purpose='subscription'
  AND c.pre_checkout IS NOT NULL AND c.first_charge IS NULL AND c.quota_delta=0
  AND o.quota<>c.quota;
DELETE FROM main.recap_refund_approvals;
INSERT INTO main.recap_refund_approvals (charge, owner, price, payload, kind, actor, approved_at, retry_after, attempts)
SELECT charge, owner, price, payload, kind, actor, approved_at, retry_after, attempts FROM finance.recap_refund_approvals;
DELETE FROM main.recap_payment_review;
INSERT INTO main.recap_payment_review (charge, owner, payload, price, created, retry_after, attempts)
SELECT charge, owner, payload, price, created, retry_after, attempts FROM finance.recap_payment_review;
DELETE FROM main.recap_plans;
INSERT INTO main.recap_plans (id, price, quota, enabled, revision, schedule_limit)
SELECT id, price, quota, enabled, revision, COALESCE(schedule_limit, CASE id WHEN 'start' THEN 5 WHEN 'plus' THEN 20 WHEN 'pro' THEN 50 WHEN 'max' THEN 100 ELSE 1 END) FROM finance.recap_plans
NATURAL LEFT JOIN (SELECT NULL AS schedule_limit);
UPDATE recap_plans SET price=250, quota=280, revision=revision+1 WHERE NOT EXISTS (SELECT 1 FROM pragma_table_info('recap_plans','finance') WHERE name='schedule_limit') AND id='plus' AND price=300 AND quota=320;
UPDATE recap_plans SET price=750, quota=875, revision=revision+1 WHERE NOT EXISTS (SELECT 1 FROM pragma_table_info('recap_plans','finance') WHERE name='schedule_limit') AND id='max' AND price=5000 AND quota=5500;
UPDATE recap_plans SET enabled=0, revision=revision+1 WHERE NOT EXISTS (SELECT 1 FROM pragma_table_info('recap_plans','finance') WHERE name='schedule_limit') AND id='pro' AND enabled=1;
DELETE FROM main.recap_recurring;
INSERT INTO main.recap_recurring (owner, plan_id, charge, expires, cancelled, pending_plan, revision, updated, notice_after)
SELECT owner, plan_id, charge, expires, cancelled, pending_plan, revision, updated, notice_after FROM finance.recap_recurring;
DELETE FROM main.recap_refunds;
INSERT INTO main.recap_refunds (charge, owner, payload, price, created)
SELECT charge, owner, payload, price, created FROM finance.recap_refunds;
DELETE FROM main.recap_sales;
INSERT INTO main.recap_sales (id, paused)
SELECT id, paused FROM finance.recap_sales;
DELETE FROM main.recap_usage;
INSERT INTO main.recap_usage (id, owner, created, kind, plan_id, delta, bytes, tokens, cached, output, actor, reason)
SELECT id, owner, created, kind, plan_id, delta, bytes, tokens, cached, output, actor, reason FROM finance.recap_usage;
COMMIT;
