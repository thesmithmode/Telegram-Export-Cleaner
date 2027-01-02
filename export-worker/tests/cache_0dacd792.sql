-- message_cache.py at 0dacd792, before the cache migration.
PRAGMA journal_mode=WAL;
            PRAGMA synchronous=NORMAL;
            PRAGMA cache_size=-8192;
            PRAGMA temp_store=MEMORY;
            PRAGMA mmap_size=268435456;

            CREATE TABLE IF NOT EXISTS messages (
                chat_id   INTEGER NOT NULL,
                topic_id  INTEGER NOT NULL DEFAULT 0,
                msg_id    INTEGER NOT NULL,
                msg_ts    INTEGER NOT NULL,
                data      BLOB    NOT NULL,
                formatted_line TEXT,
                filter_text    TEXT,
                format_version INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (chat_id, topic_id, msg_id)
            );
            CREATE INDEX IF NOT EXISTS idx_msg_ts
                ON messages(chat_id, topic_id, msg_ts, msg_id);

            -- Only identifiers of previously cached rows in the current gap.
            -- REPLACE fires INSERT even for unchanged messages. A rolled-back
            -- batch also rolls back the corresponding candidate removals.
            CREATE TEMP TABLE date_candidates (
                chat_id INTEGER, topic_id INTEGER, msg_id INTEGER,
                PRIMARY KEY (chat_id, topic_id, msg_id)
            ) WITHOUT ROWID;
            CREATE TEMP TRIGGER date_refresh_seen AFTER INSERT ON main.messages
            BEGIN
                DELETE FROM date_candidates WHERE chat_id=NEW.chat_id
                    AND topic_id=NEW.topic_id AND msg_id=NEW.msg_id;
            END;

            CREATE TABLE IF NOT EXISTS chat_id_ranges (
                chat_id   INTEGER NOT NULL,
                topic_id  INTEGER NOT NULL DEFAULT 0,
                min_id    INTEGER NOT NULL,
                max_id    INTEGER NOT NULL,
                PRIMARY KEY (chat_id, topic_id, min_id)
            );

            CREATE TABLE IF NOT EXISTS chat_id_coverage_ranges (
                chat_id    INTEGER NOT NULL,
                topic_id   INTEGER NOT NULL DEFAULT 0,
                min_id     INTEGER NOT NULL,
                max_id     INTEGER NOT NULL,
                checked_at REAL    NOT NULL DEFAULT 0,
                PRIMARY KEY (chat_id, topic_id, min_id)
            );

            CREATE TABLE IF NOT EXISTS chat_date_ranges (
                chat_id    INTEGER NOT NULL,
                topic_id   INTEGER NOT NULL DEFAULT 0,
                from_date  TEXT    NOT NULL,
                to_date    TEXT    NOT NULL,
                PRIMARY KEY (chat_id, topic_id, from_date)
            );

            CREATE TABLE IF NOT EXISTS chat_meta (
                chat_id       INTEGER NOT NULL,
                topic_id      INTEGER NOT NULL DEFAULT 0,
                last_accessed REAL    NOT NULL DEFAULT 0,
                msg_count     INTEGER NOT NULL DEFAULT 0,
                size_bytes    INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (chat_id, topic_id)
            );

            CREATE TABLE IF NOT EXISTS export_artifacts (
                chat_id         INTEGER NOT NULL,
                topic_id        INTEGER NOT NULL DEFAULT 0,
                scope           TEXT    NOT NULL DEFAULT 'full',
                format_version  INTEGER NOT NULL,
                coverage_max_id INTEGER NOT NULL,
                message_count   INTEGER NOT NULL,
                file_size       INTEGER NOT NULL,
                file_path       TEXT    NOT NULL,
                last_accessed   REAL    NOT NULL,
                created_at      REAL    NOT NULL,
                PRIMARY KEY (chat_id, topic_id, scope, format_version)
            );
            CREATE INDEX IF NOT EXISTS idx_export_artifacts_lru
                ON export_artifacts(last_accessed ASC);

            CREATE TABLE IF NOT EXISTS cache_metadata (
                key   TEXT PRIMARY KEY,
                value TEXT NOT NULL
            );
