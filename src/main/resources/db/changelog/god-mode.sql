--liquibase formatted sql

--changeset app:god-mode-from-lifetime-premium
ALTER TABLE export_premium ADD COLUMN god_mode INTEGER NOT NULL DEFAULT 0 CHECK(god_mode IN (0,1));
ALTER TABLE export_premium ADD COLUMN history_access INTEGER NOT NULL DEFAULT 1 CHECK(history_access IN (0,1));
UPDATE export_premium SET god_mode=1;
CREATE VIEW god_mode AS SELECT owner,granted_at,actor FROM export_premium WHERE god_mode=1;
--rollback DROP VIEW god_mode;
--rollback ALTER TABLE export_premium DROP COLUMN history_access;
--rollback ALTER TABLE export_premium DROP COLUMN god_mode;
