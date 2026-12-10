package dev.wildware.feed.server.domain

import dev.wildware.feed.server.db.Database

/**
 * Deleting really deletes (docs/DELETES.md, migration 082). What a deleted message, update or doc
 * said goes, and so does everything that hung on it. Only a tombstone row stays: its id, team,
 * channel and thread keys, seq, author and deleted_at, so the apps can drop it from the screen and
 * a second delete is still a quiet success. Files on it stop being served at once and the media
 * sweeper removes their stored copies ([dev.wildware.feed.server.media.Uploads.sweep]).
 */
internal object Wipe {
    /** Tables holding things put on a card, keyed by the card's update_id, message_id or request_id. */
    private val ON_A_CARD = listOf(
        "card_refs", "card_blocks", "card_fields", "card_tags", "embeds", "app_views", "reactions", "acknowledgements",
    )

    fun message(db: Database, id: String) {
        db.update("UPDATE messages SET body = '', replies = NULL, reply_value = NULL, transcript_fix = NULL WHERE team_id = :team AND id = ?", id)
        for (table in ON_A_CARD + listOf("message_mentions", "message_deliveries", "notifications")) {
            db.update("DELETE FROM $table WHERE team_id = :team AND message_id = ?", id)
        }
        card(db, "message", id)
    }

    fun update(db: Database, id: String) {
        db.update("UPDATE updates SET title = NULL, body = '' WHERE team_id = :team AND id = ?", id)
        for (table in ON_A_CARD) db.update("DELETE FROM $table WHERE team_id = :team AND update_id = ?", id)
        // The update's own alerts; a question asked on it keeps its own.
        db.update("DELETE FROM notifications WHERE team_id = :team AND update_id = ? AND message_id IS NULL AND request_id IS NULL", id)
        card(db, "update", id)
    }

    /** A doc's title and text, and every older version of it. */
    fun doc(db: Database, id: String) {
        db.update("UPDATE docs SET title = '', body = '' WHERE team_id = :team AND id = ?", id)
        db.update("DELETE FROM doc_versions WHERE team_id = :team AND doc_id = ?", id)
        db.update("DELETE FROM doc_links WHERE team_id = :team AND doc_id = ?", id)
        // The media it showed is no longer held by it: the sweeper takes what nothing else holds.
        db.update("DELETE FROM doc_media WHERE team_id = :team AND doc_id = ?", id)
    }

    private fun card(db: Database, kind: String, id: String) {
        db.update("DELETE FROM card_secrets WHERE team_id = :team AND card_kind = ? AND card_id = ?", kind, id)
        db.update("DELETE FROM card_assignees WHERE team_id = :team AND card_kind = ? AND card_id = ?", kind, id)
        // Its size and due date, and every link it is on (migration 089), as the waiting card or as the blocker.
        db.update("DELETE FROM card_work WHERE team_id = :team AND card_kind = ? AND card_id = ?", kind, id)
        db.update("DELETE FROM card_dependencies WHERE team_id = :team AND card_kind = ? AND card_id = ?", kind, id)
        db.update("DELETE FROM card_dependencies WHERE team_id = :team AND blocker_kind = ? AND blocker_id = ?", kind, id)
        // Its live statuses (migration 084): a thread that is gone has nobody working in it.
        db.update("DELETE FROM thread_statuses WHERE team_id = :team AND thread_kind = ? AND thread_id = ?", kind, id)
    }
}
