package dev.wildware.feed.server.domain

import dev.wildware.feed.server.db.Ulid
import dev.wildware.feed.server.db.Viewer
import dev.wildware.feed.server.db.longOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull as jsonLongOrNull
import java.util.Base64
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What every card shares: pin, work status, reactions and acknowledgements
 * (spec/02 §6, spec/05 §7.16, §7.17, §7.23, §7.27; TS `src/domain/cards.ts`).
 */
class Cards(private val feed: Feed) {
    private val db get() = feed.db

    data class WorkItem(
        val kind: String, val id: String, val projectId: String?, val status: String, val statusAt: Long?,
        val createdAt: Long, val title: String?, val summary: String, val author: String,
    )

    fun find(card: CardRef): CardRow? {
        val request = card.kind == "request"
        val status = if (request) "NULL" else "status"
        val statusAt = if (request) "NULL" else "status_at"
        val deleted = if (request) "NULL" else "deleted_at"
        return db.one(
            "SELECT id, project_id, pinned, $status AS status, $statusAt AS status_at, $deleted AS deleted_at FROM ${card.table} WHERE team_id = :team AND id = ?",
            card.id,
        ) { CardRow(it.getString("id"), it.getString("project_id"), it.getInt("pinned") == 1, it.getString("status"), it.longOrNull("status_at"), it.longOrNull("deleted_at")) }
            // A card in a channel this work's viewer can't read answers as missing (spec/15).
            ?.takeIf { feed.access.visible(it.projectId) }
    }

    /** [resolve], for a write: the caller needs Post on the card's channel (spec/15). */
    fun resolveToWrite(card: CardRef): CardRow = resolve(card).also { row ->
        feed.access.requirePost(row.projectId) { notFound("no such ${card.kind}: ${card.id}") }
    }

    /** Missing or deleted is `no such <kind>: <id>`. */
    fun resolve(card: CardRef): CardRow {
        val row = find(card)
        if (row == null || row.deletedAt != null) throw notFound("no such ${card.kind}: ${card.id}")
        return row
    }

    /** The card's own change event, with the TS placeholders (spec/02 surprise 15). */
    fun announce(card: CardRef, row: CardRow) {
        when (card.kind) {
            "update" -> feed.publish("update.updated", buildJsonObject {
                put("updateId", card.id); put("projectId", row.projectId ?: ""); put("pinned", row.pinned)
            })
            "message" -> feed.publish("message.updated", buildJsonObject {
                put("messageId", card.id); put("projectId", row.projectId); put("author", "")
            })
            else -> feed.publish("request.updated", buildJsonObject {
                put("requestId", card.id); put("agentId", ""); put("projectId", row.projectId)
            })
        }
    }

    fun pin(card: CardRef, pinned: Boolean): Boolean = feed.op {
        val row = resolveToWrite(card)
        if (row.pinned == pinned) return@op row.pinned
        db.update("UPDATE ${card.table} SET pinned = ? WHERE team_id = :team AND id = ?", pinned, card.id)
        val saved = find(card) ?: throw notFound("no such ${card.kind}: ${card.id}")
        announce(card, saved)
        saved.pinned
    }

    fun setStatus(card: CardRef, status: String?): String? = feed.op {
        if (card.kind !in WORKABLE) throw invalid("a ${card.kind} cannot be marked as work")
        if (status != null && status !in STATUSES) throw invalid("status must be one of: ${STATUSES.joinToString(", ")}")
        val row = resolveToWrite(card)
        if (row.status == status) return@op row.status
        // A new work state starts the card afresh on the board: back on it, and its age counted from now.
        db.update(
            "UPDATE ${card.table} SET status = ?, status_at = ?, board_hidden_at = NULL, board_kept_at = NULL WHERE team_id = :team AND id = ?",
            status, feed.now(), card.id,
        )
        // Work moving lifts an update card up the feed (migration 090).
        if (card.kind == "update") CardActivity.refresh(db, card.id)
        val saved = find(card) ?: throw notFound("no such ${card.kind}: ${card.id}")
        announce(card, saved)
        // Assigned work that moved: the agents waiting on it hear it in its thread (migration 074).
        Viewer.currentOrNull?.principal?.let { by -> feed.assignees.moved(card, saved.status, by) }
        // Cards waiting on this one count their open blockers again; one now ready is told (migration 089).
        feed.work.moved(card, row.status, saved.status)
        saved.status
    }

    fun reactions(card: CardRef): List<ReactionRow> =
        db.query("SELECT ${Rows.REACTION} FROM reactions WHERE team_id = :team AND ${card.anchor} IN (?) ORDER BY seq", card.id) { ReactionRow(Rows.reaction(it)) }

    /**
     * `reactToCard`: the card is checked before the emoji; omitting [on] toggles. A person reacts as
     * actor `human` with their [userId] (migration 055), so each person has their own.
     */
    fun react(card: CardRef, actor: String, emoji: String, on: Boolean?, userId: String? = null): Pair<List<ReactionRow>, Boolean> = feed.op {
        val row = resolveToWrite(card)
        val clean = Emoji.assert(emoji)
        val person = if (actor == Messages.HUMAN) userId ?: People.FOUNDER else ""
        val already = reactions(card).any { it.actor == actor && it.emoji == clean && (it.userId ?: "") == person }
        val wanted = on ?: !already
        var changed = false
        if (wanted && !already) {
            changed = db.update(
                "INSERT INTO reactions (team_id, id, ${card.anchor}, actor, emoji, created_at, user_id) VALUES (:team, ?, ?, ?, ?, ?, ?) " +
                    "ON CONFLICT (${card.anchor}, actor, user_id, emoji) WHERE ${card.anchor} IS NOT NULL DO NOTHING",
                Ulid.next(), card.id, actor, clean, feed.now(), person,
            ) > 0
        } else if (!wanted && already) {
            changed = db.update(
                "DELETE FROM reactions WHERE team_id = :team AND ${card.anchor} = ? AND actor = ? AND user_id = ? AND emoji = ?", card.id, actor, person, clean,
            ) > 0
        }
        if (changed) {
            feed.publish("reaction.updated", buildJsonObject {
                put("card", card.json)
                put("messageId", if (card.kind == "message") card.id else null)
                put("projectId", row.projectId)
                put("actor", actor)
                put("emoji", clean)
                put("on", wanted)
                person.takeIf { it.isNotEmpty() && it != People.FOUNDER }?.let { put("userId", it) }
            })
        }
        reactions(card) to wanted
    }

    /** One row per (agent, card), updated in place; `ack.updated` on every call. */
    fun acknowledge(agentId: String, card: CardRef, state: String): AckRow = feed.op {
        if (state !in ACK_STATES) throw invalid("state must be one of: ${ACK_STATES.joinToString(", ")}")
        db.one("SELECT id FROM agents WHERE team_id = :team AND id = ?", agentId) { it.getString(1) } ?: throw notFound("no such agent: $agentId")
        resolve(card)
        // A first claim decides who answers a thread nothing else did (docs/THREAD_RESPONDER.md).
        val claimed = if (card.kind == "message" && state in CLAIMS) feed.messages.find(card.id) else null
        val now = feed.now()
        ResponderEvents(feed).aroundClaim(claimed) { db.update(
            "INSERT INTO acknowledgements (team_id, id, agent_id, ${card.anchor}, state, created_at, updated_at) VALUES (:team, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT (agent_id, ${card.anchor}) WHERE ${card.anchor} IS NOT NULL " +
                "DO UPDATE SET state = excluded.state, updated_at = excluded.updated_at",
            Ulid.next(), agentId, card.id, state, now, now,
        ) }
        val ack = db.one(
            "SELECT ${Rows.ACK} FROM acknowledgements WHERE team_id = :team AND agent_id = ? AND ${card.anchor} = ?", agentId, card.id,
        ) { AckRow(Rows.ack(it)) }!!
        feed.publish("ack.updated", buildJsonObject {
            put("ackId", ack.id)
            put("agentId", ack.agentId)
            put("card", card.json)
            put("messageId", ack.messageId)
            put("taskId", ack.taskId)
            put("state", ack.state)
        })
        ack
    }

    /** One page of work, and where the next one starts (null at the end). */
    data class WorkPage(val items: List<WorkItem>, val next: String?)

    /**
     * `listWorkInScope`: [projectIds] null is every project. An agent [reader] (`agent:<id>`) is not
     * shown a message another agent @named other agents in, as get_messages does not show it one.
     * The first [limit] cards; [listWorkPage] sorts and pages.
     */
    fun listWork(
        projectIds: List<String>?,
        statuses: List<String>?,
        limit: Int,
        reader: String = Messages.HUMAN,
        assignedTo: String? = null,
        ready: Boolean = false,
        query: String? = null,
    ): List<WorkItem> = listWorkPage(projectIds, statuses, limit, reader, assignedTo, ready, query).items

    /**
     * [listWork] with a [sort] and paging (migration 093). [sort] null is the newest movement first;
     * "priority" is urgent first, none last, then the earliest due date (none last), then the oldest
     * card, then id. [priorities] keeps only cards with one of those words, or "none". [cursor] is
     * the previous page's `next`: a keyset over the sort key, so a card that moves between pages
     * never shifts the others; a card that itself moves can show again or be missed. It reads one card past [limit] to know whether more follow.
     */
    fun listWorkPage(
        projectIds: List<String>?,
        statuses: List<String>?,
        limit: Int,
        reader: String = Messages.HUMAN,
        assignedTo: String? = null,
        ready: Boolean = false,
        query: String? = null,
        sort: String? = null,
        priorities: List<String>? = null,
        cursor: String? = null,
    ): WorkPage {
        if (sort != null && sort != SORT_RECENT && sort != SORT_PRIORITY) throw invalid("sort must be one of: $SORT_RECENT, $SORT_PRIORITY")
        val byPriority = sort == SORT_PRIORITY
        val ranks = priorities?.map {
            val word = it.trim().lowercase()
            if (word == "none") NO_PRIORITY else WorkDetails.checkPriority(word)!!
        }
        val after = cursor?.let { decodeCursor(it, byPriority) }
        for (status in statuses.orEmpty()) if (status !in STATUSES) throw invalid("${JsText.quote(status)} is not a work state")
        if (projectIds != null && projectIds.isEmpty()) return WorkPage(emptyList(), null)
        val states = statuses ?: STATUSES
        // An empty list of states or of priorities keeps nothing.
        if (states.isEmpty() || ranks?.isEmpty() == true) return WorkPage(emptyList(), null)
        // The two card_work lookups are paid for only when the sort or the filter needs them.
        val keyed = byPriority || ranks != null
        val marks = states.joinToString(", ") { "?" }
        // Only what the reader can read; [assignedTo] (migration 074) keeps the cards assigned to them.
        val assigned = assignedTo?.let { " AND " + Assignees.assignedToSql("id") } ?: ""
        val scope = (projectIds?.let { ids -> "AND project_id IN (${ids.joinToString(", ") { "?" }})" } ?: "") + feed.access.notHidden("project_id") + assigned
        // Words in its title or text (the owner's dependency picker), any case.
        val pattern = query?.jsTrim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { "%" + it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%" }
        val params = states + projectIds.orEmpty() + listOfNotNull(assignedTo)
        // A card assigned to the reader is theirs to read, whoever else it @names.
        val (audience, heard) = if (reader == Messages.HUMAN || (assignedTo != null && assignedTo == reader)) {
            "" to emptyList()
        } else {
            " AND (author = ? OR NOT ${Mentions.directsSql("author")} OR id NOT IN (SELECT mm.message_id FROM message_mentions AS mm WHERE mm.team_id = :team) " +
                "OR id IN (SELECT mm.message_id FROM message_mentions AS mm WHERE mm.team_id = :team AND mm.agent_id = ?))" to
                listOf(reader, reader.removePrefix("agent:"))
        }
        // [ready] (migration 089): no blocker still open.
        fun readyOnly(table: String) = if (!ready) "" else " AND NOT EXISTS (SELECT 1 FROM card_dependencies AS d WHERE d.team_id = :team " +
            "AND d.card_kind = '${if (table == "updates") "update" else "message"}' AND d.card_id = $table.id AND (" +
            "(d.blocker_kind = 'update' AND d.blocker_id IN (SELECT b.id FROM updates AS b WHERE b.team_id = :team AND b.deleted_at IS NULL AND b.status IN ($OPEN_SQL))) OR " +
            "(d.blocker_kind = 'message' AND d.blocker_id IN (SELECT b.id FROM messages AS b WHERE b.team_id = :team AND b.deleted_at IS NULL AND b.status IN ($OPEN_SQL)))))"
        val matchUpdate = if (pattern == null) "" else " AND (lower(COALESCE(title, '')) LIKE ? ESCAPE '\\' OR lower(body) LIKE ? ESCAPE '\\')"
        val matchMessage = if (pattern == null) "" else " AND lower(body) LIKE ? ESCAPE '\\'"
        val updateParams = params + listOfNotNull(pattern, pattern)
        val messageParams = params + listOfNotNull(pattern) + heard
        val inner = (
            "SELECT 'update' AS kind, id, project_id, status, status_at, created_at, title, body, 'agent:' || agent_id AS author, " +
                "COALESCE(status_at, created_at) AS moved_at${workKey(keyed, "updates", "update")} FROM updates WHERE team_id = :team AND status IN ($marks) AND deleted_at IS NULL $scope${readyOnly("updates")}$matchUpdate " +
                "UNION ALL SELECT 'message' AS kind, id, project_id, status, status_at, created_at, NULL AS title, body, author, " +
                "COALESCE(status_at, created_at) AS moved_at${workKey(keyed, "messages", "message")} FROM messages WHERE team_id = :team AND status IN ($marks) AND deleted_at IS NULL $scope${readyOnly("messages")}$matchMessage$audience"
            )
        // The filter and the cursor sit outside the union, on its computed columns: ranks 1-4, 5 for none.
        val outer = StringBuilder("SELECT * FROM ($inner) AS page WHERE 1 = 1")
        val outerParams = ArrayList<Any?>()
        if (ranks != null) {
            outer.append(" AND prio_key IN (${ranks.joinToString(", ") { "?" }})")
            outerParams.addAll(ranks.map { it.toLong() })
        }
        if (after != null) {
            if (byPriority) {
                outer.append(" AND (prio_key > ? OR (prio_key = ? AND due_key > ?) OR (prio_key = ? AND due_key = ? AND created_at > ?) OR (prio_key = ? AND due_key = ? AND created_at = ? AND id > ?))")
                val (p, d, c, id) = after
                outerParams.addAll(listOf(p, p, d, p, d, c, p, d, c, id))
            } else {
                outer.append(" AND (moved_at < ? OR (moved_at = ? AND id < ?))")
                val (m, id) = after
                outerParams.addAll(listOf(m, m, id))
            }
        }
        outer.append(if (byPriority) " ORDER BY prio_key ASC, due_key ASC, created_at ASC, id ASC LIMIT ?" else " ORDER BY moved_at DESC, id DESC LIMIT ?")
        val rows = db.query(
            outer.toString(),
            *(updateParams + messageParams + outerParams).toTypedArray(), limit + 1,
        ) {
            val words = it.getString("body").jsTrim()
            val item = WorkItem(
                kind = it.getString("kind"), id = it.getString("id"), projectId = it.getString("project_id"),
                status = it.getString("status"), statusAt = it.longOrNull("status_at"), createdAt = it.getLong("created_at"),
                title = it.getString("title"),
                summary = if (words.length > WORK_SUMMARY_CHARS) words.substring(0, WORK_SUMMARY_CHARS) + "…" else words,
                author = it.getString("author"),
            )
            val key = if (byPriority) {
                listOf(JsonPrimitive(it.getLong("prio_key")), JsonPrimitive(it.getString("due_key")), JsonPrimitive(it.getLong("created_at")), JsonPrimitive(item.id))
            } else {
                listOf(JsonPrimitive(it.getLong("moved_at")), JsonPrimitive(item.id))
            }
            item to key
        }
        val page = rows.take(limit)
        val next = if (rows.size > limit && page.isNotEmpty()) encodeCursor(byPriority, page.last().second) else null
        return WorkPage(page.map { it.first }, next)
    }

    /** The columns a card is sorted by: its priority (5 for none) and due day ('9999-12-31' for none), from card_work. */
    private fun workKey(keyed: Boolean, table: String, kind: String): String {
        if (!keyed) return ""
        fun one(column: String) = "(SELECT w.$column FROM card_work AS w WHERE w.team_id = :team AND w.card_kind = '$kind' AND w.card_id = $table.id)"
        return ", COALESCE(${one("priority")}, $NO_PRIORITY) AS prio_key, COALESCE(${one("due")}, '$NO_DUE') AS due_key"
    }

    private fun encodeCursor(byPriority: Boolean, key: List<JsonPrimitive>): String =
        (if (byPriority) "p" else "r") + Base64.getUrlEncoder().withoutPadding().encodeToString(JsonArray(key).toString().toByteArray())

    /** A cursor's key, checked: its sort must be the one asked for now. */
    private fun decodeCursor(cursor: String, byPriority: Boolean): List<Any> {
        val bad = invalid("cursor is not one this list gave: start again without it")
        if (cursor.length < 2 || cursor[0] != (if (byPriority) 'p' else 'r')) {
            if (cursor.firstOrNull() == 'p' || cursor.firstOrNull() == 'r') throw invalid("this cursor is for the other sort: use the same sort as the call that gave it")
            throw bad
        }
        val parts = runCatching {
            Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(cursor.substring(1)))).jsonArray.map { it.jsonPrimitive }
        }.getOrNull() ?: throw bad
        fun long(i: Int) = parts[i].takeIf { !it.isString }?.jsonLongOrNull ?: throw bad
        fun text(i: Int) = parts[i].takeIf { it.isString }?.content ?: throw bad
        return if (byPriority) {
            if (parts.size != 4) throw bad
            listOf(long(0), text(1), long(2), text(3))
        } else {
            if (parts.size != 2) throw bad
            listOf(long(0), text(1))
        }
    }

    companion object {
        val STATUSES = listOf("todo", "in_progress", "blocked", "done", "cancelled")
        /** The states that keep a waiting card waiting (migration 089), as SQL. */
        private const val OPEN_SQL = "'todo', 'in_progress', 'blocked'"
        val ACK_STATES = listOf("thinking", "read", "done")
        /** The acknowledgements that claim a person's message (docs/THREAD_RESPONDER.md). */
        private val CLAIMS = listOf("thinking", "done")
        private val WORKABLE = listOf("update", "message")
        const val WORK_SUMMARY_CHARS = 240
        const val SORT_RECENT = "recent"
        const val SORT_PRIORITY = "priority"
        /** What a card with no priority sorts as (after low, which is 4), and a card with no due day. */
        private const val NO_PRIORITY = 5
        private const val NO_DUE = "9999-12-31"

        /** `oneCard`: ids trimmed, blank is absent; exactly one must be named. */
        fun oneCard(update: String? = null, message: String? = null, request: String? = null): CardRef {
            val given = listOf("update" to update, "message" to message, "request" to request)
                .mapNotNull { (kind, id) -> id?.jsTrim()?.takeIf { it.isNotEmpty() }?.let { CardRef(kind, it) } }
            if (given.isEmpty()) throw invalid("name one of: update, message, request")
            if (given.size > 1) throw invalid("name one of: update, message, request — not ${given.size} of them")
            return given.single()
        }
    }
}

/** `assertEmoji` (spec/02 §7.8). */
object Emoji {
    const val MAX_LENGTH = 24
    val SHORTCODES = linkedMapOf(
        "eyes" to "👀", "tick" to "✅", "check" to "✅", "white_check_mark" to "✅", "done" to "✅",
        "+1" to "👍", "thumbsup" to "👍", "-1" to "👎", "thumbsdown" to "👎", "tada" to "🎉", "rocket" to "🚀",
        "heart" to "❤️", "thinking" to "🤔", "thinking_face" to "🤔", "warning" to "⚠️", "x" to "❌",
        "fire" to "🔥", "pray" to "🙏", "smile" to "😄",
    )

    fun assert(raw: String): String {
        val trimmed = raw.jsTrim()
        if (trimmed.isEmpty()) throw invalid("emoji is required")
        SHORTCODES[trimmed.trimStart(':').trimEnd(':').lowercase()]?.let { return it }
        if (trimmed.length > MAX_LENGTH) throw invalid("an emoji is at most $MAX_LENGTH characters")
        if (JsText.hasSpace(trimmed)) throw invalid("an emoji has no spaces in it")
        if (trimmed.all { it.code <= 0x7f }) {
            throw invalid(
                "${JsText.quote(trimmed)} is not an emoji. Send the character itself, or one of: " +
                    SHORTCODES.keys.take(8).joinToString(", "),
            )
        }
        return trimmed
    }
}
