--liquibase formatted sql

--changeset app:recover-bot-users
-- Legacy connections could write child rows without enforcing foreign keys.
-- Recover only known IDs. Never infer chat identities, roles or payment data.
WITH activity AS (
    SELECT bot_user_id, started_at AS seen, COALESCE(finished_at, started_at) AS latest,
           CASE WHEN status IN ('COMPLETED','FAILED') THEN 1 ELSE 0 END AS exports,
           CASE WHEN status='COMPLETED' THEN COALESCE(messages_count,0) ELSE 0 END AS messages,
           CASE WHEN status='COMPLETED' THEN COALESCE(bytes_count,0) ELSE 0 END AS bytes
    FROM export_events
    UNION ALL
    SELECT bot_user_id, created_at, updated_at, 0, 0, 0 FROM chat_subscriptions
    UNION ALL
    SELECT bot_user_id, created_at, COALESCE(last_login_at,created_at), 0, 0, 0
    FROM dashboard_users WHERE bot_user_id=telegram_id
)
INSERT INTO bot_users(bot_user_id, first_seen, last_seen, total_exports, total_messages, total_bytes)
SELECT a.bot_user_id, MIN(seen), MAX(latest), SUM(exports), SUM(messages), SUM(bytes)
FROM activity a
WHERE NOT EXISTS (SELECT 1 FROM bot_users b WHERE b.bot_user_id=a.bot_user_id)
GROUP BY a.bot_user_id;
