package dev.wildware.feed.server.domain

import dev.wildware.feed.server.db.Database

/**
 * When an update card last had something happen (migration 090): the newest of its own time, its
 * last work-state change and its last live reply that isn't a follow line. The apps sort by the same
 * rule; the server keeps it so the feed pages cards by it, and an old card with a new reply comes
 * back on the first page.
 */
object CardActivity {
    /** Works [updateId]'s activity out again from its rows: after a reply lands or is unsent, or its work moves. */
    fun refresh(db: Database, updateId: String) {
        val lastReply = "coalesce((SELECT max(m.created_at) FROM messages AS m WHERE m.team_id = updates.team_id AND m.update_id = updates.id " +
            "AND m.deleted_at IS NULL AND coalesce(m.source, '') <> '${Messages.FOLLOW}'), 0)"
        db.update(
            "UPDATE updates SET activity_at = ${db.greatest(db.greatest("created_at", "coalesce(status_at, 0)"), lastReply)} WHERE team_id = :team AND id = ?",
            updateId,
        )
    }
}
