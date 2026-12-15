--liquibase formatted sql

--changeset app:recover-export-chats
-- Preserve historical grouping by local row ID. The missing Telegram
-- identity cannot be inferred. Never create a target for a subscription.
INSERT INTO chats(id, canonical_chat_id, chat_id_raw, chat_type, first_seen, last_seen)
SELECT e.chat_ref_id, 'missing-chat:' || e.chat_ref_id, '', 'missing',
       MIN(e.started_at), MAX(COALESCE(e.finished_at, e.started_at))
FROM export_events e
WHERE NOT EXISTS (SELECT 1 FROM chats c WHERE c.id=e.chat_ref_id)
  AND e.chat_ref_id NOT IN (SELECT chat_ref_id FROM chat_subscriptions)
GROUP BY e.chat_ref_id;
