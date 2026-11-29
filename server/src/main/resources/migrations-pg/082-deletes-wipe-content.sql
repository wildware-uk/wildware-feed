-- Migration 082 for Postgres, the twin of migrations/082-deletes-wipe-content.sql: scrub what was
-- deleted before deletes really deleted, and take a deleted update's comments with it.
UPDATE messages SET deleted_at = (
	SELECT u.deleted_at FROM updates AS u WHERE u.team_id = messages.team_id AND u.id = messages.update_id
)
WHERE deleted_at IS NULL AND update_id IS NOT NULL AND request_id IS NULL
	AND EXISTS (SELECT 1 FROM updates AS u WHERE u.team_id = messages.team_id AND u.id = messages.update_id AND u.deleted_at IS NOT NULL);

UPDATE messages SET body = '', replies = NULL, reply_value = NULL
WHERE deleted_at IS NOT NULL AND (body <> '' OR replies IS NOT NULL OR reply_value IS NOT NULL);
UPDATE updates SET title = NULL, body = '' WHERE deleted_at IS NOT NULL AND (body <> '' OR title IS NOT NULL);
UPDATE docs SET title = '', body = '' WHERE deleted_at IS NOT NULL AND (body <> '' OR title <> '');

DELETE FROM doc_versions WHERE EXISTS (SELECT 1 FROM docs AS d WHERE d.team_id = doc_versions.team_id AND d.id = doc_versions.doc_id AND d.deleted_at IS NOT NULL);
DELETE FROM doc_links WHERE EXISTS (SELECT 1 FROM docs AS d WHERE d.team_id = doc_links.team_id AND d.id = doc_links.doc_id AND d.deleted_at IS NOT NULL);

-- What hung on a deleted message or update.
DELETE FROM card_refs WHERE EXISTS (SELECT 1 FROM messages AS x WHERE x.team_id = card_refs.team_id AND x.id = card_refs.message_id AND x.deleted_at IS NOT NULL);
DELETE FROM card_refs WHERE EXISTS (SELECT 1 FROM updates AS x WHERE x.team_id = card_refs.team_id AND x.id = card_refs.update_id AND x.deleted_at IS NOT NULL);
DELETE FROM card_blocks WHERE EXISTS (SELECT 1 FROM messages AS x WHERE x.team_id = card_blocks.team_id AND x.id = card_blocks.message_id AND x.deleted_at IS NOT NULL);
DELETE FROM card_blocks WHERE EXISTS (SELECT 1 FROM updates AS x WHERE x.team_id = card_blocks.team_id AND x.id = card_blocks.update_id AND x.deleted_at IS NOT NULL);
DELETE FROM card_fields WHERE EXISTS (SELECT 1 FROM messages AS x WHERE x.team_id = card_fields.team_id AND x.id = card_fields.message_id AND x.deleted_at IS NOT NULL);
DELETE FROM card_fields WHERE EXISTS (SELECT 1 FROM updates AS x WHERE x.team_id = card_fields.team_id AND x.id = card_fields.update_id AND x.deleted_at IS NOT NULL);
DELETE FROM card_tags WHERE EXISTS (SELECT 1 FROM messages AS x WHERE x.team_id = card_tags.team_id AND x.id = card_tags.message_id AND x.deleted_at IS NOT NULL);
DELETE FROM card_tags WHERE EXISTS (SELECT 1 FROM updates AS x WHERE x.team_id = card_tags.team_id AND x.id = card_tags.update_id AND x.deleted_at IS NOT NULL);
DELETE FROM embeds WHERE EXISTS (SELECT 1 FROM messages AS x WHERE x.team_id = embeds.team_id AND x.id = embeds.message_id AND x.deleted_at IS NOT NULL);
DELETE FROM embeds WHERE EXISTS (SELECT 1 FROM updates AS x WHERE x.team_id = embeds.team_id AND x.id = embeds.update_id AND x.deleted_at IS NOT NULL);
DELETE FROM app_views WHERE EXISTS (SELECT 1 FROM messages AS x WHERE x.team_id = app_views.team_id AND x.id = app_views.message_id AND x.deleted_at IS NOT NULL);
DELETE FROM app_views WHERE EXISTS (SELECT 1 FROM updates AS x WHERE x.team_id = app_views.team_id AND x.id = app_views.update_id AND x.deleted_at IS NOT NULL);
DELETE FROM reactions WHERE EXISTS (SELECT 1 FROM messages AS x WHERE x.team_id = reactions.team_id AND x.id = reactions.message_id AND x.deleted_at IS NOT NULL);
DELETE FROM reactions WHERE EXISTS (SELECT 1 FROM updates AS x WHERE x.team_id = reactions.team_id AND x.id = reactions.update_id AND x.deleted_at IS NOT NULL);
DELETE FROM acknowledgements WHERE EXISTS (SELECT 1 FROM messages AS x WHERE x.team_id = acknowledgements.team_id AND x.id = acknowledgements.message_id AND x.deleted_at IS NOT NULL);
DELETE FROM acknowledgements WHERE EXISTS (SELECT 1 FROM updates AS x WHERE x.team_id = acknowledgements.team_id AND x.id = acknowledgements.update_id AND x.deleted_at IS NOT NULL);
DELETE FROM message_mentions WHERE EXISTS (SELECT 1 FROM messages AS x WHERE x.team_id = message_mentions.team_id AND x.id = message_mentions.message_id AND x.deleted_at IS NOT NULL);
DELETE FROM message_deliveries WHERE EXISTS (SELECT 1 FROM messages AS x WHERE x.team_id = message_deliveries.team_id AND x.id = message_deliveries.message_id AND x.deleted_at IS NOT NULL);
DELETE FROM notifications WHERE EXISTS (SELECT 1 FROM messages AS x WHERE x.team_id = notifications.team_id AND x.id = notifications.message_id AND x.deleted_at IS NOT NULL);
DELETE FROM notifications WHERE message_id IS NULL AND request_id IS NULL AND EXISTS (SELECT 1 FROM updates AS x WHERE x.team_id = notifications.team_id AND x.id = notifications.update_id AND x.deleted_at IS NOT NULL);
DELETE FROM card_secrets WHERE card_kind = 'message' AND EXISTS (SELECT 1 FROM messages AS x WHERE x.team_id = card_secrets.team_id AND x.id = card_secrets.card_id AND x.deleted_at IS NOT NULL);
DELETE FROM card_secrets WHERE card_kind = 'update' AND EXISTS (SELECT 1 FROM updates AS x WHERE x.team_id = card_secrets.team_id AND x.id = card_secrets.card_id AND x.deleted_at IS NOT NULL);
DELETE FROM card_assignees WHERE card_kind = 'message' AND EXISTS (SELECT 1 FROM messages AS x WHERE x.team_id = card_assignees.team_id AND x.id = card_assignees.card_id AND x.deleted_at IS NOT NULL);
DELETE FROM card_assignees WHERE card_kind = 'update' AND EXISTS (SELECT 1 FROM updates AS x WHERE x.team_id = card_assignees.team_id AND x.id = card_assignees.card_id AND x.deleted_at IS NOT NULL);
