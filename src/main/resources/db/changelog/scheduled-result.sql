--liquibase formatted sql

--changeset app:scheduled-result
CREATE TABLE scheduled_results (
    owner INTEGER NOT NULL,
    task TEXT NOT NULL,
    schedule_id INTEGER NOT NULL,
    revision TEXT NOT NULL,
    run INTEGER NOT NULL,
    export_id TEXT NOT NULL,
    status TEXT NOT NULL CHECK(status IN ('preparing','ready','failed','delivered')),
    delivery_id TEXT,
    error_code TEXT,
    PRIMARY KEY(owner, task),
    CHECK ((status = 'preparing' AND delivery_id IS NULL AND error_code IS NULL)
        OR (status IN ('ready','delivered') AND delivery_id IS NOT NULL AND error_code IS NULL)
        OR (status = 'failed' AND delivery_id IS NULL AND error_code IS NOT NULL))
);
--rollback DROP TABLE scheduled_results;
