--liquibase formatted sql

--changeset app:recap-mass-compensation
CREATE TABLE recap_compensation_incidents (
    id TEXT PRIMARY KEY,
    starts INTEGER NOT NULL,
    ends INTEGER NOT NULL CHECK(ends > starts),
    actor TEXT NOT NULL,
    created INTEGER NOT NULL DEFAULT (unixepoch())
);
CREATE TABLE recap_compensation_awards (
    incident_id TEXT NOT NULL REFERENCES recap_compensation_incidents(id),
    owner INTEGER NOT NULL,
    grant_id TEXT NOT NULL UNIQUE REFERENCES recap_grants(id),
    amount INTEGER NOT NULL CHECK(amount > 0),
    created INTEGER NOT NULL,
    PRIMARY KEY (incident_id, owner)
);
--rollback DROP TABLE recap_compensation_awards;
--rollback DROP TABLE recap_compensation_incidents;
