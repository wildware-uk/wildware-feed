package dev.wildware.feed.server.domain

import dev.wildware.feed.server.db.Viewer

/**
 * Tells the uploading agent, once, that a video won't play everywhere (migration 092). A video's
 * warning is set when it is probed, which happens after the upload, and the agent may attach it
 * before or after. So both ends call [check]: whichever comes second finds a warning and a card, and
 * says it. `playback_noted_at` makes sure it is said once. The line is the server's own (a status
 * line, no bell for the owner) and names only the agent; it does not make anybody follow the thread.
 */
class PlaybackNotes(private val feed: Feed) {
    private class Found(val agentId: String, val filename: String?, val updateId: String?, val messageId: String?, val requestId: String?)

    /** [check] for each of [mediaIds]. Never fails what called it. */
    fun checkAll(mediaIds: List<String>) = mediaIds.forEach { check(it) }

    fun check(mediaId: String) {
        runCatching {
            // Claimed in one statement, so two callers at once can't both say it.
            val found = feed.db.one(
                "UPDATE media SET playback_noted_at = ? WHERE team_id = :team AND id = ? AND playback_noted_at IS NULL AND playback_warning IS NOT NULL " +
                    "AND agent_id IS NOT NULL AND removed_at IS NULL AND (update_id IS NOT NULL OR message_id IS NOT NULL OR request_id IS NOT NULL) " +
                    "RETURNING agent_id, filename, update_id, message_id, request_id",
                feed.now(), mediaId,
            ) { Found(it.getString(1), it.getString(2), it.getString(3), it.getString(4), it.getString(5)) } ?: return
            val warning = feed.db.one("SELECT playback_warning FROM media WHERE team_id = :team AND id = ?", mediaId) { it.getString(1) } ?: return
            val name = feed.db.one("SELECT name FROM agents WHERE team_id = :team AND id = ? AND revoked_at IS NULL", found.agentId) { it.getString(1) } ?: return
            val file = found.filename?.takeIf { it.isNotBlank() }?.let { Assignees.quiet(it) } ?: "a video"
            val body = "flagged a video that won't play everywhere\n\n@$name: $file (media $mediaId): $warning"
            // Media on a message goes where that message is (an update's, a request's or a reply's thread).
            val thread = when {
                found.messageId != null -> Viewer.system { feed.messages.find(found.messageId) }?.let { Subscriptions.threadOf(it) }
                found.updateId != null -> Subscriptions.Thread("update", found.updateId)
                found.requestId != null -> Subscriptions.Thread("request", found.requestId)
                else -> null
            } ?: return
            Viewer.system {
                feed.messages.post(
                    Messages.Post(
                        author = Messages.HUMAN,
                        body = body,
                        updateId = if (thread.kind == "update") thread.id else null,
                        replyTo = if (thread.kind == "message") thread.id else null,
                        requestId = if (thread.kind == "request") thread.id else null,
                        statusLine = true,
                        noFollow = true,
                    ),
                )
            }
        }.onFailure { System.err.println("playback note for $mediaId: ${it.message}") }
    }
}
