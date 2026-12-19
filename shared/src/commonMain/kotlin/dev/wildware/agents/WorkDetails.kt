package dev.wildware.agents

import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * Details on work (docs/WORK_DETAILS.md, server migration 089): a size in story points, a due date,
 * a priority, and the other work cards a card waits on.
 */

/** The priorities a work card can have, most urgent first; none is no priority. */
object WorkPriorities {
    val all: List<String> = listOf("urgent", "high", "medium", "low")
}

/** A card at the other end of a link. [open] is whether its state is still todo, in progress or blocked. */
@Serializable
data class WorkLinkView(
    val kind: String = "",
    val id: String = "",
    val projectId: String? = null,
    val title: String = "",
    val status: String? = null,
    val open: Boolean = false,
)

/**
 * A card's details. [openBlockers] counts every open card it waits on, ones the reader can't see
 * too; [blockedBy] and [blocks] list only the ones it can. [ready] is true when nothing open is left.
 */
@Serializable
data class WorkDetailsView(
    val card: CardRef,
    val projectId: String? = null,
    val status: String? = null,
    val size: Int? = null,
    /** A date with no time, as YYYY-MM-DD. */
    val due: String? = null,
    /** One of [WorkPriorities.all], or null for none. */
    val priority: String? = null,
    val blockedBy: List<WorkLinkView> = emptyList(),
    val blocks: List<WorkLinkView> = emptyList(),
    val openBlockers: Int = 0,
    val ready: Boolean = true,
)

/** `GET /api/work`: every card in the team with details, as this person sees them, and the sizes allowed. */
@Serializable
data class AllWorkDetails(
    val details: List<WorkDetailsView> = emptyList(),
    val sizes: List<Int> = emptyList(),
    val priorities: List<String> = emptyList(),
)

/** A work card found by words, for the "waits on" picker. */
@Serializable
data class WorkMatchView(
    val card: CardRef,
    val projectId: String? = null,
    val status: String? = null,
    val title: String = "",
)

@Serializable
private data class WorkMatches(val work: List<WorkMatchView> = emptyList())

/**
 * One change to a card's details. A field is changed only when its `set` flag is true: [size] or
 * [due] null with the flag clears it. [add] and [remove] are cards it waits on.
 */
data class WorkChange(
    val setSize: Boolean,
    val size: Int?,
    val setDue: Boolean,
    val due: String?,
    val add: List<CardRef>,
    val remove: List<CardRef>,
    val setPriority: Boolean = false,
    val priority: String? = null,
) {
    companion object {
        fun size(size: Int?) = WorkChange(true, size, false, null, emptyList(), emptyList())
        fun due(due: String?) = WorkChange(false, null, true, due, emptyList(), emptyList())
        fun priority(priority: String?) = WorkChange(false, null, false, null, emptyList(), emptyList(), true, priority)
        fun add(card: CardRef) = WorkChange(false, null, false, null, listOf(card), emptyList())
        fun remove(card: CardRef) = WorkChange(false, null, false, null, emptyList(), listOf(card))
    }

    internal val json: JsonObject get() = buildJsonObject {
        if (setSize) put("size", size?.let(::JsonPrimitive) ?: JsonNull)
        if (setDue) put("due", due?.let(::JsonPrimitive) ?: JsonNull)
        if (setPriority) put("priority", priority?.let(::JsonPrimitive) ?: JsonNull)
        if (add.isNotEmpty()) put("add", JsonArray(add.map { it.ref() }))
        if (remove.isNotEmpty()) put("remove", JsonArray(remove.map { it.ref() }))
    }

    private fun CardRef.ref() = buildJsonObject { put("kind", kind); put("id", id) }
}

private fun CardRef.workPath() = "api/cards/${kind.encodeURLPathPart()}/${id.encodeURLPathPart()}/work"

/** Every card with details in the team, as this person sees them. */
@Throws(Exception::class)
suspend fun DashboardClient.allWorkDetails(): AllWorkDetails =
    http.get("api/work") { authorise() }.decoded()

/** [card]'s details. */
@Throws(Exception::class)
suspend fun DashboardClient.workDetails(card: CardRef): WorkDetailsView =
    http.get(card.workPath()) { authorise() }.decoded()

/** Work cards whose title or words hold [query], newest first, at most [limit] (1 to 50). */
@Throws(Exception::class)
suspend fun DashboardClient.searchWork(query: String, limit: Int): List<WorkMatchView> =
    http.get("api/work") {
        authorise()
        parameter("q", query)
        parameter("limit", limit)
    }.decoded<WorkMatches>().work

/** Changes [card]'s details; needs Post on its channel. Gives the details as they are now. */
@Throws(Exception::class)
suspend fun DashboardClient.changeWork(card: CardRef, change: WorkChange): WorkDetailsView =
    http.post(card.workPath()) {
        authorise()
        contentType(ContentType.Application.Json)
        setBody(change.json)
    }.decoded()

/** The stream event that says a card's details changed: read them again. */
const val CardWorkEvent = "card.work"

/** The card in a `card.work` event, or null when the payload isn't one. */
fun cardWorkCard(event: StreamEvent): CardRef? {
    if (event.type != CardWorkEvent) return null
    val card = event.payload?.get("card") as? JsonObject ?: return null
    val kind = (card["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    val id = (card["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    return CardRef(kind, id)
}
