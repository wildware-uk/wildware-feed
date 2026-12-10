package dev.wildware.feed.server.domain

import dev.wildware.feed.server.db.Viewer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Pictures, videos, sounds and files shown in docs (migration 088, docs/DOC_MEDIA.md).
 *
 * A doc's text names uploaded media as `![caption](media:<id>)` (shown in place: a picture, a
 * video or a sound, by the media's kind) or `[name](media:<id>)` (a file to open or download).
 * Each save checks every media it names: in this team, with bytes, and something the saver may
 * read. Each kept version records the media it names in `doc_media`, so:
 * - media named by any kept version is never swept as an unused upload or removed for its age, and
 *   restoring an old version still shows it. A file on a card still goes with the card: once the
 *   card is deleted, docs list it as missing;
 * - whoever can read a doc's channel can fetch the media its kept versions name;
 * - deleting a doc drops its rows, and media nothing else holds is swept later.
 */
class DocMedia(private val feed: Feed) {
    private val db get() = feed.db

    private class Row(
        val agentId: String?, val author: String, val card: CardRef?, val taskId: String?,
        val feedbackId: String?, val sha256: String, val removed: Boolean,
    )

    private fun row(id: String): Row? = db.one(
        "SELECT agent_id, author, update_id, message_id, request_id, task_id, feedback_id, sha256, removed_at FROM media WHERE team_id = :team AND id = ?", id,
    ) { rs ->
        val card = rs.getString(3)?.let { CardRef("update", it) } ?: rs.getString(4)?.let { CardRef("message", it) } ?: rs.getString(5)?.let { CardRef("request", it) }
        Row(rs.getString(1), rs.getString(2), card, rs.getString(6), rs.getString(7), rs.getString(8) ?: "", rs.getObject(9) != null)
    }

    /**
     * Refuse [body] if it names media the saver can't put in a doc. [docId] is the doc being saved
     * (null for a new one): media its kept versions already name always passes, so a restore or
     * someone else's edit never trips on media they didn't add.
     */
    fun check(docId: String?, body: String) {
        val ids = DocMediaRefs.ids(body)
        if (ids.size > MAX_MEDIA) throw invalid("a doc may show at most $MAX_MEDIA media: split it into linked docs")
        val known = if (docId == null) emptySet() else linkedTo(docId)
        for (id in ids) {
            if (id in known) continue
            val row = row(id) ?: throw notFound("no such media: $id. Upload it first (create_upload), then put media:<id> in the doc")
            if (row.feedbackId != null) throw invalid("media $id was sent with feedback, so it can't go in a doc")
            if (row.removed) throw invalid("media $id was removed, so it can't go in a doc")
            if (row.sha256.isEmpty()) throw invalid("media $id has no bytes yet: finish uploading it first")
            if (!mayUse(id, row)) throw notFound("no such media: $id")
        }
    }

    /** Whether this work's viewer may name media [id] in a doc: they can read it already, or uploaded it. */
    private fun mayUse(id: String, row: Row): Boolean {
        val who = Viewer.currentOrNull ?: return true
        if (inVisibleDoc(id)) return true
        val card = row.card
        if (card != null) {
            return if (who.isAgent) feed.threads.mayFetch(who.id, card) else feed.cards.find(card) != null
        }
        return if (who.isAgent) row.agentId == who.id else row.author == "human" && row.agentId == null
    }

    /** Whether some live doc in a channel this work's viewer can read names media [id] in a kept version. */
    fun inVisibleDoc(id: String): Boolean = db.query(
        "SELECT DISTINCT d.project_id FROM doc_media AS m JOIN docs AS d ON d.team_id = m.team_id AND d.id = m.doc_id " +
            "WHERE m.team_id = :team AND m.media_id = ? AND d.deleted_at IS NULL",
        id,
    ) { it.getString(1) }.any { feed.access.visible(it) }

    /** Every media the kept versions of [docId] name. */
    private fun linkedTo(docId: String): Set<String> =
        db.query("SELECT DISTINCT media_id FROM doc_media WHERE team_id = :team AND doc_id = ?", docId) { it.getString(1) }.toSet()

    /** Record the media version [version] of [docId] names, and forget versions no longer kept. */
    fun link(docId: String, version: Long, body: String, oldestKept: Long) {
        for (id in DocMediaRefs.ids(body).take(MAX_MEDIA)) {
            db.update("INSERT INTO doc_media (team_id, doc_id, version, media_id) VALUES (:team, ?, ?, ?)", docId, version, id)
        }
        db.update("DELETE FROM doc_media WHERE team_id = :team AND doc_id = ? AND version < ?", docId, oldestKept)
    }

    /**
     * The media [body] names, in order, each as the apps' media JSON (the same shape a message's
     * media has). Media that is gone (never there, swept, or on a deleted card, which is not served)
     * is `{"id": …, "missing": true}`.
     */
    fun views(body: String): List<JsonObject> {
        val ids = DocMediaRefs.ids(body).take(MAX_MEDIA)
        if (ids.isEmpty()) return emptyList()
        val found = Reads(db, feed.clock).mediaForMany("id", ids)
        val deleted = onDeletedCards(ids)
        return ids.map { id ->
            found[id]?.firstOrNull()?.takeIf { id !in deleted }
                ?: buildJsonObject { put("id", id); put("missing", true) }
        }
    }

    /**
     * Which of [ids] are on an update or a message that was deleted. The media routes no longer serve
     * them (a file goes with its card) and the sweeper takes them, doc or no doc.
     */
    fun onDeletedCards(ids: List<String>): Set<String> {
        if (ids.isEmpty()) return emptySet()
        return ids.distinct().chunked(500).flatMap { chunk ->
            db.query(
                "SELECT m.id FROM media AS m WHERE m.team_id = :team AND m.id IN (${chunk.joinToString(",") { "?" }}) AND (" +
                    "EXISTS (SELECT 1 FROM updates AS u WHERE u.team_id = :team AND u.id = m.update_id AND u.deleted_at IS NOT NULL) OR " +
                    "EXISTS (SELECT 1 FROM messages AS x WHERE x.team_id = :team AND x.id = m.message_id AND x.deleted_at IS NOT NULL))",
                *chunk.toTypedArray(),
            ) { it.getString(1) }
        }.toSet()
    }

    companion object {
        /** The most media one doc may name. */
        const val MAX_MEDIA = 200
    }
}

/** `![caption](media:<id>)` and `[name](media:<id>)` in markdown, outside code. */
object DocMediaRefs {
    data class Ref(val id: String, val text: String, val embed: Boolean)

    private val REF = Regex("""(!?)\[([^\[\]\r\n]*)]\(media:([0-9A-Za-z]{1,64})(?:\s+"[^"\r\n]*")?\)""")
    private val FENCE = Regex("(?m)^ {0,3}(```|~~~)[\\s\\S]*?(^ {0,3}\\1[^\\n]*$|\\z)")
    private val INLINE_CODE = Regex("`[^`\\n]*`")

    fun parse(text: String): List<Ref> {
        val plain = INLINE_CODE.replace(FENCE.replace(text, ""), "")
        return REF.findAll(plain).map { Ref(it.groupValues[3], it.groupValues[2], it.groupValues[1] == "!") }.toList()
    }

    /** The media ids [text] names, each once, in order. */
    fun ids(text: String): List<String> = parse(text).map { it.id }.distinct()
}

val Feed.docMedia: DocMedia get() = DocMedia(this)
