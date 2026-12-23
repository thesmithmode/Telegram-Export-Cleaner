--liquibase formatted sql

--changeset app:schedule-limits
ALTER TABLE recap_plans ADD COLUMN schedule_limit INTEGER NOT NULL DEFAULT 1 CHECK(schedule_limit BETWEEN 1 AND 100);
UPDATE recap_plans SET schedule_limit=CASE id WHEN 'start' THEN 5 WHEN 'plus' THEN 20 WHEN 'pro' THEN 50 WHEN 'max' THEN 100 ELSE 1 END;
ALTER TABLE recap_checkouts ADD COLUMN schedule_limit INTEGER NOT NULL DEFAULT 1 CHECK(schedule_limit BETWEEN 1 AND 100);
UPDATE recap_checkouts SET schedule_limit=CASE plan_id WHEN 'start' THEN 5 WHEN 'plus' THEN 20 WHEN 'pro' THEN 50 WHEN 'max' THEN 100 ELSE 1 END;
ALTER TABLE recap_orders ADD COLUMN schedule_limit INTEGER NOT NULL DEFAULT 1 CHECK(schedule_limit BETWEEN 1 AND 100);
UPDATE recap_orders SET schedule_limit=CASE plan_id WHEN 'start' THEN 5 WHEN 'plus' THEN 20 WHEN 'pro' THEN 50 WHEN 'max' THEN 100 ELSE 1 END;
UPDATE recap_plans SET price=250, quota=280, revision=revision+1 WHERE id='plus' AND price=300 AND quota=320;
UPDATE recap_plans SET price=750, quota=875, revision=revision+1 WHERE id='max' AND price=5000 AND quota=5500;
UPDATE recap_plans SET enabled=0, revision=revision+1 WHERE id='pro' AND enabled=1;
ALTER TABLE recap_adjustments ADD COLUMN old_schedule_limit INTEGER NOT NULL DEFAULT 1;
UPDATE recap_adjustments SET old_schedule_limit=CASE old_plan_id WHEN 'start' THEN 5 WHEN 'plus' THEN 20 WHEN 'pro' THEN 50 WHEN 'max' THEN 100 ELSE 1 END;
