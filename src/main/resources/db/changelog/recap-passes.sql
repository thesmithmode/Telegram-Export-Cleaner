--liquibase formatted sql

--changeset app:recap-passes
CREATE TABLE recap_orders (
    id TEXT PRIMARY KEY,
    owner INTEGER NOT NULL,
    price INTEGER NOT NULL,
    quota INTEGER NOT NULL,
    max_bytes INTEGER NOT NULL,
    created INTEGER NOT NULL,
    checkout TEXT UNIQUE,
    reserved_until INTEGER,
    charge TEXT UNIQUE,
    expires INTEGER,
    remaining INTEGER NOT NULL,
    reminder INTEGER NOT NULL DEFAULT 0,
    refunded INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX recap_orders_owner ON recap_orders(owner,expires);
CREATE INDEX recap_orders_reminders ON recap_orders(expires) WHERE refunded=0 AND charge IS NOT NULL AND reminder<>1;
--rollback DROP TABLE recap_orders;

--changeset app:recap-free-day
CREATE TABLE recap_free_day (
    owner INTEGER PRIMARY KEY,
    day INTEGER NOT NULL,
    used INTEGER NOT NULL
);
--rollback DROP TABLE recap_free_day;
