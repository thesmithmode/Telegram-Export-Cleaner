--liquibase formatted sql

--changeset app:announcements
CREATE TABLE announcements (
    id TEXT PRIMARY KEY NOT NULL,
    body TEXT NOT NULL,
    created INTEGER NOT NULL DEFAULT (unixepoch()),
    started INTEGER,
    cancelled INTEGER,
    pause_until INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE announcement_targets (
    announcement TEXT NOT NULL REFERENCES announcements(id) ON DELETE CASCADE,
    owner INTEGER NOT NULL CHECK(owner>0),
    status TEXT NOT NULL DEFAULT 'QUEUED',
    attempts INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY(announcement,owner)
);
CREATE INDEX idx_announcement_queue ON announcement_targets(status,announcement,owner);
--rollback DROP TABLE announcement_targets;
--rollback DROP TABLE announcements;
