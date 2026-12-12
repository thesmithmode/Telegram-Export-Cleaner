--liquibase formatted sql

--changeset app:recap-admin
CREATE TABLE recap_sales (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    paused INTEGER NOT NULL DEFAULT 0 CHECK (paused IN (0, 1))
);
INSERT INTO recap_sales(id) VALUES (1);

-- Keep the Telegram invoice payload private even for administration.
ALTER TABLE recap_orders ADD COLUMN admin_ref TEXT;
ALTER TABLE recap_orders ADD COLUMN paid_day INTEGER NOT NULL DEFAULT 0;
ALTER TABLE recap_orders ADD COLUMN paid_today INTEGER NOT NULL DEFAULT 0;
ALTER TABLE recap_orders ADD COLUMN compensations INTEGER NOT NULL DEFAULT 0 CHECK (compensations BETWEEN 0 AND 5);
UPDATE recap_orders SET admin_ref = lower(hex(randomblob(16)));
CREATE UNIQUE INDEX recap_orders_admin_ref ON recap_orders(admin_ref);
CREATE INDEX recap_orders_settled ON recap_orders(expires DESC, admin_ref) WHERE charge IS NOT NULL;
--rollback DROP INDEX recap_orders_settled;
--rollback DROP INDEX recap_orders_admin_ref;
--rollback ALTER TABLE recap_orders DROP COLUMN compensations;
--rollback ALTER TABLE recap_orders DROP COLUMN paid_today;
--rollback ALTER TABLE recap_orders DROP COLUMN paid_day;
--rollback ALTER TABLE recap_orders DROP COLUMN admin_ref;
--rollback DROP TABLE recap_sales;
