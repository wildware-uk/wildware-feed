package dev.wildware.feed.server.domain

import dev.wildware.feed.server.db.Ulid
import dev.wildware.feed.server.http.Wire
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A live status on a thread (docs/THREAD_STATUS.md): one short line per agent per thread, saying
 * what it is doing now, why it is blocked or what it waits on. The agent rewrites it as it goes
 * instead of posting "still working" comments. Setting it posts nothing and doesn't move the card;
 * it publishes `thread_status.updated`, so open apps redraw it at once.
 *
 * A thread is named the way post_message names one: by its update, its question, or any message in
 * it. The status hangs on the thread's root, so every way of naming one thread lands on one row.
 */
class ThreadStatuses(private val feed: Feed) {
    private val db get() = feed.db

    class Row(
        val id: String,
        val thread: CardRef,
        val projectId: String?,
        val agentId: String,
        val agentName: String?,
        val state: String,
        val text: String,
        val createdAt: Long,
        val updatedAt: Long,
    ) {
        /** As the owner's apps read it. */
        val json: JsonObject get() = buildJsonObject {
            put("card", thread.json)
            put("projectId", projectId)
            put("agentId", agentId)
            put("agentName", agentName)
            put("state", state)
            put("text", text)
            put("createdAt", createdAt)
            put("updatedAt", updatedAt)
        }

        /** As an agent reads it, in get_messages and set_thread_status. */
        val mcp: JsonObject get() = buildJsonObject {
            put("agent_id", agentId)
            put("agent_name", agentName)
            put("state", state)
            put("text", text)
            put("updated_at", Wire.isoOf(updatedAt))
        }
    }

    /** The root of the thread [at] is in, checked for a write: the caller needs Post on its channel. */
    private fun rootToWrite(at: CardRef): Pair<CardRef, String?> {
        val (thread, projectId) = Subscriptions(db, feed.clock).threadAt(at)
        val root = CardRef(thread.kind, thread.id)
        feed.cards.resolveToWrite(root)
        return root to projectId
    }

    /** The thread [at] is in, for a read. */
    fun rootOf(at: CardRef): CardRef = Subscriptions(db, feed.clock).threadAt(at).first.let { CardRef(it.kind, it.id) }

    /**
     * Agent [agentId] sets its status on the thread [at] is in: creates it or replaces it. [state]
     * left out keeps the one it had ("working" for a new one). [text] null or blank, or [clear],
     * removes it. Returns the status as it now is, or null once removed.
     */
    fun set(agentId: String, at: CardRef, text: String?, state: String?, clear: Boolean): Row? = feed.op {
        val (root, projectId) = rootToWrite(at)
        val words = text?.jsTrim().orEmpty()
        val before = find(root, agentId)
        if (clear || words.isEmpty()) {
            if (state != null && state !in STATES) throw invalid("state must be one of: ${STATES.joinToString(", ")}")
            remove(root, projectId, before, Messages.AGENT_PREFIX + agentId)
            return@op null
        }
        if (state != null && state !in STATES) throw invalid("state must be one of: ${STATES.joinToString(", ")}")
        val length = words.codePointCount(0, words.length)
        if (length > TEXT_MAX) throw invalid("text is at most $TEXT_MAX characters (this is $length): say the one thing that matters now")
        val next = state ?: before?.state ?: WORKING
        val now = feed.now()
        db.update(
            "INSERT INTO thread_statuses (team_id, id, thread_kind, thread_id, project_id, agent_id, state, text, created_at, updated_at) " +
                "VALUES (:team, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT (team_id, thread_kind, thread_id, agent_id) DO UPDATE SET state = excluded.state, text = excluded.text, updated_at = excluded.updated_at",
            Ulid.next(now), root.kind, root.id, projectId, agentId, next, words, now, now,
        )
        val saved = find(root, agentId)!!
        announce(root, projectId, agentId, "set", saved.state, before?.state, Messages.AGENT_PREFIX + agentId)
        saved
    }

    /** A person clears [agentId]'s status on the thread [at] is in. True when there was one. */
    fun clear(at: CardRef, agentId: String, by: String): Boolean = feed.op {
        val (root, projectId) = rootToWrite(at)
        val before = find(root, agentId) ?: return@op false
        remove(root, projectId, before, by)
        true
    }

    private fun remove(root: CardRef, projectId: String?, before: Row?, by: String) {
        if (before == null) return
        db.update("DELETE FROM thread_statuses WHERE team_id = :team AND id = ?", before.id)
        announce(root, projectId, before.agentId, "clear", null, before.state, by)
    }

    /** Every status on the thread rooted at [root], newest first. */
    fun on(root: CardRef): List<Row> = rows("t.thread_kind = ? AND t.thread_id = ?", root.kind, root.id)

    /**
     * The statuses this work's viewer may see (spec/15: none from a channel they can't read), newest
     * first, at most [limit]. The apps hold them all and redraw a card from them.
     */
    fun visible(limit: Int = LIST_MAX): List<Row> =
        rows("1 = 1" + feed.access.notHidden("t.project_id"), limit = limit)

    private fun find(root: CardRef, agentId: String): Row? =
        rows("t.thread_kind = ? AND t.thread_id = ? AND t.agent_id = ?", root.kind, root.id, agentId).firstOrNull()

    private fun rows(where: String, vararg args: Any?, limit: Int = LIST_MAX): List<Row> = db.query(
        "SELECT t.id, t.thread_kind, t.thread_id, t.project_id, t.agent_id, a.name, t.state, t.text, t.created_at, t.updated_at " +
            "FROM thread_statuses AS t LEFT JOIN agents AS a ON a.team_id = t.team_id AND a.id = t.agent_id " +
            "WHERE t.team_id = :team AND $where ORDER BY t.updated_at DESC, t.seq DESC LIMIT ?",
        *args, limit,
    ) {
        Row(
            it.getString(1), CardRef(it.getString(2), it.getString(3)), it.getString(4), it.getString(5), it.getString(6),
            it.getString(7), it.getString(8), it.getLong(9), it.getLong(10),
        )
    }

    /**
     * `thread_status.updated`: ids, as every event. [alert] is true when it moved into blocked or
     * waiting, which is the one change that tells people's phones (Working and Done are quiet).
     */
    private fun announce(root: CardRef, projectId: String?, agentId: String, action: String, state: String?, previous: String?, by: String) {
        feed.publish(EVENT, buildJsonObject {
            put("card", root.json)
            put("projectId", projectId)
            put("agentId", agentId)
            put("action", action)
            put("state", state)
            put("previous", previous)
            put("alert", state != null && state in ALERTING && state != previous)
            put("actor", by)
        })
    }

    companion object {
        const val EVENT = "thread_status.updated"
        const val WORKING = "working"
        val STATES = listOf(WORKING, "blocked", "waiting", "done")

        /** The states a change into tells people. */
        val ALERTING = setOf("blocked", "waiting")
        const val TEXT_MAX = 280

        /** The most one read hands the apps: the newest. */
        const val LIST_MAX = 500
    }
}
