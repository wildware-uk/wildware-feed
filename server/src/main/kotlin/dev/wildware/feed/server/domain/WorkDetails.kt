package dev.wildware.feed.server.domain

import dev.wildware.feed.server.db.Viewer
import dev.wildware.feed.server.db.longOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.LocalDate

/**
 * Details on work (migration 089, docs/WORK_DETAILS.md, spec/16 §6): a size in story points, a due
 * date, and the other work cards a card depends on.
 *
 * A card waits on its blockers. A blocker is open while its state is todo, in progress or blocked;
 * done or cancelled closes it, and so does taking the work mark off it. A card with no open blocker
 * is ready. When the last open blocker stops holding a card (it closes, loses its work mark, is
 * deleted or is taken off), the waiting card's thread gets a line that tells its assignees and the
 * agent handling it ([unblocked]), once: a blocker opened and closed again does not repeat it.
 *
 * Changing details needs Post on the card's channel; a blocker only needs to be readable, in any
 * channel of the team. A card can't depend on itself, nor on a card that already depends on it,
 * directly or through others. Reads list only the linked cards the reader can read, but the count of
 * open blockers counts them all, so a card never looks ready when it is not.
 */
class WorkDetails(private val feed: Feed) {
    private val db get() = feed.db

    /** A card at the other end of a link, as a reader sees it. */
    data class Linked(val card: CardRef, val projectId: String?, val title: String, val status: String?) {
        val open: Boolean get() = status in OPEN

        val json: JsonObject get() = buildJsonObject {
            put("kind", card.kind)
            put("id", card.id)
            put("projectId", projectId)
            put("title", title)
            put("status", status)
            put("open", open)
        }

        val toolJson: JsonObject get() = buildJsonObject {
            put("kind", card.kind)
            put("id", card.id)
            put("project_id", projectId)
            put("title", title)
            put("status", status)
            put("done", !open)
        }
    }

    /** One card's details. [openBlockers] counts every open blocker, readable or not. */
    data class Details(
        val card: CardRef,
        val projectId: String?,
        val status: String?,
        val size: Int?,
        val due: String?,
        val priority: String?,
        val blockedBy: List<Linked>,
        val blocks: List<Linked>,
        val openBlockers: Int,
    ) {
        val ready: Boolean get() = openBlockers == 0
        val empty: Boolean get() = size == null && due == null && priority == null && blockedBy.isEmpty() && blocks.isEmpty() && openBlockers == 0

        /** What the owner's apps read. */
        val json: JsonObject get() = buildJsonObject {
            put("card", card.json)
            put("projectId", projectId)
            put("status", status)
            put("size", size?.let(::JsonPrimitive) ?: JsonNull)
            put("due", due?.let(::JsonPrimitive) ?: JsonNull)
            put("priority", priority?.let(::JsonPrimitive) ?: JsonNull)
            put("blockedBy", JsonArray(blockedBy.map { it.json }))
            put("blocks", JsonArray(blocks.map { it.json }))
            put("openBlockers", openBlockers)
            put("ready", ready)
        }
    }

    private class Info(val card: CardRef, val projectId: String?, val status: String?, val deleted: Boolean, val title: String)

    /** One card's details. A card this viewer can't read, or a deleted one, answers as missing. */
    fun of(card: CardRef): Details {
        checkKind(card)
        feed.cards.resolve(card)
        return forCards(listOf(card)).getValue(card)
    }

    /** The details of each card in [cards], readable or not (the caller has checked them). */
    fun forCards(cards: Collection<CardRef>): Map<CardRef, Details> {
        val wanted = cards.filter { it.kind in WORKABLE }.distinct()
        if (wanted.isEmpty()) return emptyMap()
        val sizes = HashMap<CardRef, Triple<Int?, String?, String?>>()
        val blockers = HashMap<CardRef, MutableList<CardRef>>()
        val dependents = HashMap<CardRef, MutableList<CardRef>>()
        for ((kind, group) in wanted.groupBy { it.kind }) {
            for (chunk in group.map { it.id }.chunked(CHUNK)) {
                val marks = chunk.joinToString(", ") { "?" }
                db.query("SELECT card_id, size, due, priority FROM card_work WHERE team_id = :team AND card_kind = ? AND card_id IN ($marks)", kind, *chunk.toTypedArray()) {
                    CardRef(kind, it.getString(1)) to Triple(it.longOrNull("size")?.toInt(), it.getString(3), PRIORITIES.getOrNull((it.longOrNull("priority")?.toInt() ?: 0) - 1))
                }.forEach { (card, value) -> sizes[card] = value }
                db.query(
                    "SELECT card_id, blocker_kind, blocker_id FROM card_dependencies WHERE team_id = :team AND card_kind = ? AND card_id IN ($marks) ORDER BY seq",
                    kind, *chunk.toTypedArray(),
                ) { CardRef(kind, it.getString(1)) to CardRef(it.getString(2), it.getString(3)) }
                    .forEach { (card, blocker) -> blockers.getOrPut(card) { mutableListOf() } += blocker }
                db.query(
                    "SELECT blocker_id, card_kind, card_id FROM card_dependencies WHERE team_id = :team AND blocker_kind = ? AND blocker_id IN ($marks) ORDER BY seq",
                    kind, *chunk.toTypedArray(),
                ) { CardRef(kind, it.getString(1)) to CardRef(it.getString(2), it.getString(3)) }
                    .forEach { (blocker, card) -> dependents.getOrPut(blocker) { mutableListOf() } += card }
            }
        }
        val info = info(wanted + blockers.values.flatten() + dependents.values.flatten())
        fun shown(refs: List<CardRef>?) = refs.orEmpty().mapNotNull { info[it] }
            .filter { !it.deleted && feed.access.visible(it.projectId) }
            .map { Linked(it.card, it.projectId, it.title, it.status) }
        return wanted.associateWith { card ->
            val own = info[card]
            val (size, due, priority) = sizes[card] ?: Triple(null, null, null)
            Details(
                card = card,
                projectId = own?.projectId,
                status = own?.status,
                size = size,
                due = due,
                priority = priority,
                blockedBy = shown(blockers[card]),
                blocks = shown(dependents[card]),
                openBlockers = blockers[card].orEmpty().count { b -> info[b]?.let { !it.deleted && it.status in OPEN } == true },
            )
        }
    }

    /**
     * Every work card this viewer can read that has a size, a due date, a priority or a link: what the owner's
     * apps hold so the feed can show its chips without asking per card.
     */
    fun all(): List<Details> {
        val cards = LinkedHashSet<CardRef>()
        db.query("SELECT card_kind, card_id FROM card_work WHERE team_id = :team ORDER BY seq") { CardRef(it.getString(1), it.getString(2)) }.forEach { cards += it }
        db.query("SELECT card_kind, card_id, blocker_kind, blocker_id FROM card_dependencies WHERE team_id = :team ORDER BY seq") {
            CardRef(it.getString(1), it.getString(2)) to CardRef(it.getString(3), it.getString(4))
        }.forEach { (card, blocker) -> cards += card; cards += blocker }
        val info = info(cards)
        val readable = cards.filter { c -> info[c]?.let { !it.deleted && it.status != null && feed.access.visible(it.projectId) } == true }
        return forCards(readable).values.filter { !it.empty }
    }

    /**
     * Change [card]'s details as [actor] (`agent:<id>` or `member:<id>`). [size], [due] and [priority]
     * (one of [PRIORITIES]) are left alone when null; a [Given] null clears them. [add] and [remove] are blockers. A given [status]
     * moves the card's work state in the same call, as set_status does.
     *
     * Everything is checked before anything is written, so a refused change leaves the card as it was.
     */
    fun change(
        card: CardRef,
        size: Given<Int?>? = null,
        due: Given<String?>? = null,
        add: List<CardRef> = emptyList(),
        remove: List<CardRef> = emptyList(),
        actor: String,
        status: Given<String?>? = null,
        priority: Given<String?>? = null,
    ): Details = feed.op {
        checkKind(card)
        val details = size != null || due != null || priority != null || add.isNotEmpty() || remove.isNotEmpty()
        status?.value?.let { if (it !in Cards.STATUSES) throw invalid("status must be one of: ${Cards.STATUSES.joinToString(", ")}") }
        val row = feed.cards.resolveToWrite(card)
        if (details && status != null && status.value == null) {
            throw invalid("taking the work mark off clears the card's details: unmark it alone, without size, due, priority or depends_on")
        }
        val workAfter = if (status != null) status.value else row.status
        if (details && workAfter == null) {
            throw invalid("this card is not work yet: mark it with a status (todo, in progress…) first, then give it a size, a due date, a priority or blockers")
        }
        size?.value?.let { if (it !in SIZES) throw invalid("size must be one of ${SIZES.joinToString(", ")} story points, or null for none") }
        val day = due?.value?.let(::checkDue)
        val rank = priority?.value?.let(::checkPriority)

        // The links: every one is checked against the team's links as they will be, before any is written.
        val links = links()
        val removing = remove.distinct()
        removing.forEach { links[card]?.remove(it) }
        val have = links[card].orEmpty().toSet()
        val fresh = add.distinct().filter { it !in removing && it !in have }
        if (have.size + fresh.size > MAX_BLOCKERS) throw invalid("a card can wait on at most $MAX_BLOCKERS others (it would be ${have.size + fresh.size})")
        for (blocker in fresh) {
            if (blocker == card) throw invalid("a card can't depend on itself")
            if (blocker.kind !in WORKABLE) throw invalid("a ${blocker.kind} can't block work: only an update or a post that is work")
            val other = feed.cards.resolve(blocker)
            if (other.status == null) throw invalid("${JsText.quote(feed.assignees.cardTitle(blocker))} is not work: mark it with a status before this card can depend on it")
            if (reaches(links, blocker, card)) {
                throw invalid(
                    "that would make a loop: ${JsText.quote(feed.assignees.cardTitle(blocker))} already depends on this card, directly or through other cards",
                )
            }
            links.getOrPut(card) { mutableListOf() } += blocker
        }

        // Checked: now write.
        if (status != null) feed.cards.setStatus(card, status.value)
        val touched = LinkedHashSet<CardRef>()
        val now = feed.now()
        if (size != null || due != null || priority != null) {
            val before = db.one("SELECT size, due, priority FROM card_work WHERE team_id = :team AND card_kind = ? AND card_id = ?", card.kind, card.id) {
                Triple(it.longOrNull("size")?.toInt(), it.getString(2), it.longOrNull("priority")?.toInt())
            }
            val newSize = if (size != null) size.value else before?.first
            val newDue = if (due != null) day else before?.second
            val newPriority = if (priority != null) rank else before?.third
            if (before == null || before.first != newSize || before.second != newDue || before.third != newPriority) {
                if (newSize == null && newDue == null && newPriority == null) {
                    db.update("DELETE FROM card_work WHERE team_id = :team AND card_kind = ? AND card_id = ?", card.kind, card.id)
                } else if (before == null) {
                    db.update(
                        "INSERT INTO card_work (team_id, card_kind, card_id, size, due, priority, updated_by, updated_at) VALUES (:team, ?, ?, ?, ?, ?, ?, ?)",
                        card.kind, card.id, newSize, newDue, newPriority, actor, now,
                    )
                } else {
                    db.update(
                        "UPDATE card_work SET size = ?, due = ?, priority = ?, updated_by = ?, updated_at = ? WHERE team_id = :team AND card_kind = ? AND card_id = ?",
                        newSize, newDue, newPriority, actor, now, card.kind, card.id,
                    )
                }
                touched += card
            }
        }

        // An open blocker taken off, whose closing the card was not told about yet, can leave it ready.
        val untold = if (removing.isEmpty()) emptySet() else untoldBlockers(card)
        var freed: CardRef? = null
        for (blocker in removing) {
            if (db.update(
                    "DELETE FROM card_dependencies WHERE team_id = :team AND card_kind = ? AND card_id = ? AND blocker_kind = ? AND blocker_id = ?",
                    card.kind, card.id, blocker.kind, blocker.id,
                ) > 0
            ) {
                touched += card
                touched += blocker
                if (blocker in untold && info(listOf(blocker))[blocker]?.let { !it.deleted && it.status in OPEN } == true) freed = blocker
            }
        }
        for (blocker in fresh) {
            db.update(
                "INSERT INTO card_dependencies (team_id, card_kind, card_id, blocker_kind, blocker_id, created_by, created_at) VALUES (:team, ?, ?, ?, ?, ?, ?)",
                card.kind, card.id, blocker.kind, blocker.id, actor, now,
            )
            touched += card
            touched += blocker
        }
        announce(touched)
        freed?.let { settle(listOf(card), it, Freed.UNLINKED) }
        forCards(listOf(card)).getValue(card)
    }

    /** How a card's last open blocker stopped holding it. */
    private enum class Freed(val said: String) {
        DONE("is done"),
        CANCELLED("was cancelled"),
        UNMARKED("is no longer work"),
        DELETED("was deleted"),
        UNLINKED("was taken off the cards it waits on"),
    }

    /**
     * [card]'s work state moved from [before] to [after]: the cards waiting on it count their
     * open blockers again, and any it was the last open blocker of are told they are ready.
     */
    fun moved(card: CardRef, before: String?, after: String?) {
        if (card.kind !in WORKABLE) return
        if ((before in OPEN) == (after in OPEN)) return
        val waiting = dependentsOf(card)
        // Its blockers count it in "Blocks N" only while it is open, so they read again too.
        announce(waiting + blockersOf(card))
        if (waiting.isEmpty() || after in OPEN) return
        val how = when (after) {
            "done" -> Freed.DONE
            "cancelled" -> Freed.CANCELLED
            else -> Freed.UNMARKED
        }
        settle(untoldDependents(card), card, how)
    }

    /** A card about to be deleted, with what its delete changes for the cards linked to it. */
    class Leaving internal constructor(internal val card: CardRef, internal val linked: List<CardRef>, internal val untold: List<CardRef>, internal val open: Boolean)

    /** Read before [card] is deleted, then pass to [left] after: its links go with it. */
    fun leaving(card: CardRef): Leaving = Leaving(
        card,
        linkedTo(card),
        untoldDependents(card),
        card.kind in WORKABLE && info(listOf(card))[card]?.status in OPEN,
    )

    /** [Leaving.card] was deleted: the cards it was linked to read again, and any it last held up are told they are ready. */
    fun left(gone: Leaving) {
        announce(gone.linked)
        if (gone.open) settle(gone.untold, gone.card, Freed.DELETED)
    }

    /**
     * Each card in [waiting] that is still open and now waits on nothing open is told so in its thread,
     * once: its links are marked told, and only a link added later can tell it again. [blocker] is the
     * card that last held it up, [how] how it stopped.
     */
    private fun settle(waiting: Collection<CardRef>, blocker: CardRef, how: Freed) {
        if (waiting.isEmpty()) return
        val details = forCards(waiting)
        for (card in waiting) {
            val d = details[card] ?: continue
            if (d.openBlockers > 0 || d.status !in OPEN) continue
            db.update(
                "UPDATE card_dependencies SET told_at = ? WHERE team_id = :team AND card_kind = ? AND card_id = ? AND told_at IS NULL",
                feed.now(), card.kind, card.id,
            )
            // The line is the server's own: the waiting card may be in a channel the mover can't post in.
            Viewer.system { runCatching { unblocked(card, d.projectId, blocker, how) } }
        }
    }

    /**
     * The line in [card]'s thread saying its last open blocker [blocker] stopped holding it: it names
     * the agents assigned to it and the agent handling its thread, so they hear it, and says which
     * people are assigned. Nobody to tell: no line. It names [blocker] only when everyone who can read
     * [card] can read it too.
     */
    private fun unblocked(card: CardRef, projectId: String?, blocker: CardRef, how: Freed) {
        val assignees = feed.assignees.on(card).filter { feed.access.canRead(it.principal, projectId) }
        val handler = Responders(db).now(Subscriptions.Thread(card.kind, card.id))?.agent
        val agents = (assignees.filter { it.kind == Assignees.AGENT }.map { it.id to it.name } + listOfNotNull(handler?.let { it.id to it.name }))
            .distinctBy { it.first }
            .filter { (id, _) -> feed.access.canRead(Viewer.AGENT + id, projectId) }
        val people = assignees.filter { it.kind == Assignees.PERSON }
        if (agents.isEmpty() && people.isEmpty()) return
        val body = StringBuilder()
        if (nameable(blocker, projectId)) {
            body.append(Assignees.quiet(feed.assignees.cardTitle(blocker))).append(", the last card this was waiting on, ")
        } else {
            body.append("The last card this was waiting on ")
        }
        body.append(how.said).append("\n\n")
        if (agents.isNotEmpty()) body.append(agents.joinToString(", ") { "@" + it.second }).append(": ")
        body.append(Assignees.quiet(feed.assignees.cardTitle(card))).append(" is unblocked and ready to pick up")
        if (people.isNotEmpty()) body.append(" (").append(people.joinToString(", ") { Assignees.quiet(it.name) }).append(", it is yours)")
        body.append(".")
        feed.messages.post(
            Messages.Post(
                author = Messages.HUMAN,
                body = body.toString(),
                updateId = if (card.kind == "update") card.id else null,
                replyTo = if (card.kind == "message") card.id else null,
                statusLine = true,
            ),
        )
    }

    /** Whether everyone who can read channel [projectId] can read [blocker] too, so its title can be said there. */
    private fun nameable(blocker: CardRef, projectId: String?): Boolean {
        val other = feed.cards.find(blocker)?.projectId ?: return true
        if (other == projectId) return true
        val readers = runCatching { feed.access.channelEntries(other) }.getOrNull() ?: return false
        return readers.all { it.level >= ChannelAccess.Level.READ || !feed.access.canRead(it.principal, projectId) }
    }

    /** Every card linked to [card], either way: read before it is deleted, to [announce] them after. */
    fun linkedTo(card: CardRef): List<CardRef> = (blockersOf(card) + dependentsOf(card)).distinct()

    /** `card.work {card, projectId}` for each card whose details changed: apps read them again, as their viewer. */
    fun announce(cards: Collection<CardRef>) {
        if (cards.isEmpty()) return
        val info = info(cards)
        for (card in cards) {
            val row = info[card] ?: continue
            if (row.deleted) continue
            feed.publish("card.work", buildJsonObject {
                put("card", card.json)
                put("projectId", row.projectId)
            })
        }
    }

    private fun blockersOf(card: CardRef): List<CardRef> = db.query(
        "SELECT blocker_kind, blocker_id FROM card_dependencies WHERE team_id = :team AND card_kind = ? AND card_id = ? ORDER BY seq", card.kind, card.id,
    ) { CardRef(it.getString(1), it.getString(2)) }

    private fun dependentsOf(card: CardRef): List<CardRef> = db.query(
        "SELECT card_kind, card_id FROM card_dependencies WHERE team_id = :team AND blocker_kind = ? AND blocker_id = ? ORDER BY seq", card.kind, card.id,
    ) { CardRef(it.getString(1), it.getString(2)) }

    /** The cards waiting on [card] whose link to it has not told them they are ready. */
    private fun untoldDependents(card: CardRef): List<CardRef> = db.query(
        "SELECT card_kind, card_id FROM card_dependencies WHERE team_id = :team AND blocker_kind = ? AND blocker_id = ? AND told_at IS NULL ORDER BY seq",
        card.kind, card.id,
    ) { CardRef(it.getString(1), it.getString(2)) }

    /** The blockers of [card] whose link has not told it it is ready. */
    private fun untoldBlockers(card: CardRef): Set<CardRef> = db.query(
        "SELECT blocker_kind, blocker_id FROM card_dependencies WHERE team_id = :team AND card_kind = ? AND card_id = ? AND told_at IS NULL",
        card.kind, card.id,
    ) { CardRef(it.getString(1), it.getString(2)) }.toSet()

    /** Every link in the team, in one read: each card to the cards it waits on. */
    private fun links(): HashMap<CardRef, MutableList<CardRef>> {
        val out = HashMap<CardRef, MutableList<CardRef>>()
        db.query("SELECT card_kind, card_id, blocker_kind, blocker_id FROM card_dependencies WHERE team_id = :team") {
            CardRef(it.getString(1), it.getString(2)) to CardRef(it.getString(3), it.getString(4))
        }.forEach { (card, blocker) -> out.getOrPut(card) { mutableListOf() } += blocker }
        return out
    }

    /** Whether [from] waits on [to] in [links], directly or through other cards. */
    private fun reaches(links: Map<CardRef, List<CardRef>>, from: CardRef, to: CardRef): Boolean {
        val seen = HashSet<CardRef>()
        val queue = ArrayDeque(listOf(from))
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            if (next == to) return true
            if (!seen.add(next)) continue
            if (seen.size > SEARCH_MAX) throw invalid("these cards depend on too many others to check for a loop")
            links[next]?.let(queue::addAll)
        }
        return false
    }

    /** Each card's channel, state and title, deleted or not, whoever can read it. */
    private fun info(cards: Collection<CardRef>): Map<CardRef, Info> {
        val out = HashMap<CardRef, Info>()
        for ((kind, group) in cards.filter { it.kind in WORKABLE }.distinct().groupBy { it.kind }) {
            for (chunk in group.map { it.id }.chunked(CHUNK)) {
                val marks = chunk.joinToString(", ") { "?" }
                val sql = if (kind == "update") {
                    "SELECT id, project_id, status, deleted_at, title, body FROM updates WHERE team_id = :team AND id IN ($marks)"
                } else {
                    "SELECT id, project_id, status, deleted_at, NULL AS title, body FROM messages WHERE team_id = :team AND id IN ($marks)"
                }
                db.query(sql, *chunk.toTypedArray()) {
                    val title = it.getString(5)?.takeIf { t -> t.jsTrim().isNotEmpty() } ?: it.getString(6) ?: ""
                    Info(CardRef(kind, it.getString(1)), it.getString(2), it.getString(3), it.longOrNull("deleted_at") != null, Reads.cut(Reads.firstLine(title), Board.TITLE_MAX))
                }.forEach { out[it.card] = it }
            }
        }
        return out
    }

    private fun checkKind(card: CardRef) {
        if (card.kind !in WORKABLE) throw invalid("a ${card.kind} cannot carry work details: only an update or a post, which are work")
    }

    companion object {
        /** The sizes a card can have, in story points. */
        val SIZES = listOf(1, 2, 3, 5, 8, 13)

        /** The priorities a card can have, most urgent first: stored as 1 to 4 (migration 093), said as these words. */
        val PRIORITIES = listOf("urgent", "high", "medium", "low")

        /** A priority word as its stored number (1 urgent to 4 low), or null for none. */
        fun checkPriority(word: String?): Int? {
            if (word == null) return null
            val at = PRIORITIES.indexOf(word.trim().lowercase())
            if (at < 0) throw invalid("priority must be one of ${PRIORITIES.joinToString(", ")}, or null for none")
            return at + 1
        }

        /** States that keep a card waiting on this one. */
        val OPEN = setOf("todo", "in_progress", "blocked")

        /** States that close a blocker and can tell a waiting card it is ready. */
        private val CLOSING = setOf("done", "cancelled")

        const val MAX_BLOCKERS = 50
        private const val SEARCH_MAX = 2000
        private const val CHUNK = 200
        private val WORKABLE = listOf("update", "message")
        private val DAY = Regex("""\d{4}-\d{2}-\d{2}""")

        /** A due date: a day, `YYYY-MM-DD`, with no time. */
        fun checkDue(text: String): String {
            val trimmed = text.trim()
            if (!DAY.matches(trimmed) || runCatching { LocalDate.parse(trimmed) }.isFailure) {
                throw invalid("due must be a date as YYYY-MM-DD (like 2026-03-31), or null for none")
            }
            return trimmed
        }
    }
}

val Feed.work: WorkDetails get() = WorkDetails(this)
