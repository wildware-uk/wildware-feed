package dev.wildware.feed.parity

import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * Reads, checked differentially. In record mode (against the TS server) it builds a rich database
 * and saves every read response; in compare mode (against another server opened on the same data
 * directory) it asks the same questions and wants the same answers, byte for byte, apart from the
 * stream position and the clock.
 *
 * PARITY_READS=record|compare, PARITY_READS_FILE=<path>. Skipped when PARITY_READS is unset.
 */
// First of all classes: the others mint agents, which would change `agentNames` after recording.
@org.junit.jupiter.api.Order(1)
class ReadParityTest : ParityTest() {
    @Serializable
    data class Recorded(val path: String, val status: Int, val contentType: String?, val cacheControl: String?, val body: String)

    private val mode = System.getenv("PARITY_READS")
    private val file get() = File(System.getenv("PARITY_READS_FILE") ?: error("set PARITY_READS_FILE"))

    @Test
    fun `reads answer the same on the same database`() = parity(timeout = kotlin.time.Duration.parse("10m")) {
        assumeTrue(mode == "record" || mode == "compare", "set PARITY_READS=record or compare")
        if (mode == "record") record() else compare()
    }

    /**
     * Reads go through one device, made at the end of seeding and handed to compare mode in the
     * file, so they work against a server with or without the login cookie. Its own entry in
     * `/api/devices` (its last-seen time moves with every read) is left out of the comparison.
     */
    private suspend fun record() {
        val (paths, deleted) = seed()
        val reader = Device.signIn(READER)
        val deletedEntry = Recorded(DELETED_ENTRY, 0, null, null, Parity.json.encodeToString(ListSerializer(String.serializer()), deleted))
        val recorded = listOf(Recorded(READER_ENTRY, 0, null, null, reader.token), deletedEntry) + paths.map { path ->
            val r = reader.get(path)
            Recorded(path, r.status.value, r.headers[HttpHeaders.ContentType], r.headers[HttpHeaders.CacheControl], r.bodyAsText())
        }
        file.parentFile?.mkdirs()
        file.writeText(Parity.json.encodeToString(ListSerializer(Recorded.serializer()), recorded))
        println("recorded ${recorded.size} reads to $file")
    }

    private suspend fun compare() {
        val all = Parity.json.decodeFromString(ListSerializer(Recorded.serializer()), file.readText())
        val reader = Device("", all.first { it.path == READER_ENTRY }.body)
        val deleted = all.firstOrNull { it.path == DELETED_ENTRY }
            ?.let { Parity.json.decodeFromString(ListSerializer(String.serializer()), it.body).toSet() }.orEmpty()
        val recorded = all.filter { it.path != READER_ENTRY && it.path != DELETED_ENTRY }
        // Only the Kotlin server wipes what a deleted card left behind; another TS server would not.
        val wipedAlerts = if (!Parity.kotlin) emptyList()
        else recorded.firstOrNull { it.path == "/api/notifications" }?.let { alertsOf(it.body, deleted) }.orEmpty()
        val failures = mutableListOf<String>()
        for (recordedWant in recorded) {
            val r = reader.get(recordedWant.path)
            val (wantBody, gotBody) = inActivityOrder(recordedWant.path, withoutWiped(recordedWant.body, wipedAlerts), r.bodyAsText(), recorded, reader)
            val want = recordedWant.copy(body = wantBody)
            val got = Recorded(want.path, r.status.value, r.headers[HttpHeaders.ContentType], r.headers[HttpHeaders.CacheControl], gotBody)
            val problems = buildList {
                if (got.status != want.status) add("status ${got.status}, want ${want.status}")
                if (got.contentType != want.contentType) add("content-type ${got.contentType}, want ${want.contentType}")
                if (got.cacheControl != want.cacheControl) add("cache-control ${got.cacheControl}, want ${want.cacheControl}")
                val a = normalise(reformatted(got.body, wipedAlerts))
                val b = normalise(want.body)
                if (a != b) add("body differs at ${a.zip(b).indexOfFirst { (x, y) -> x != y }.let { if (it < 0) minOf(a.length, b.length) else it }}:\n  got  ${excerpt(a, b)}\n  want ${excerpt(b, a)}")
            }
            if (problems.isNotEmpty()) failures += "${want.path}: ${problems.joinToString("; ")}"
        }
        println("compared ${recorded.size} reads, ${failures.size} differ")
        if (failures.isNotEmpty()) fail(failures.joinToString("\n\n"))
    }

    /** The stream position and the clock differ between any two servers; everything else must not. */
    private fun normalise(body: String) = kotlinAdditions.fold(withoutReader(body)) { text, (_, pattern) -> pattern.replace(text, "") }
        .replaceFirst(Regex("^\\{\"seq\":\\d+,\"at\":\"[^\"]*\""), "{\"seq\":0,\"at\":\"\"")
        .replaceFirst(Regex("^\\{\"at\":\"[^\"]*\""), "{\"at\":\"\"")

    /**
     * Keys the Kotlin server adds on purpose, each with why, taken out before comparing. Each pattern
     * matches only the empty value a TS-built database has, so a filled one still differs. The TS
     * server is retired; add to this list rather than loosening the comparison.
     */
    private val kotlinAdditions: List<Pair<String, Regex>> = if (!Parity.kotlin) emptyList() else listOf(
        // Who answers each thread (docs/THREAD_RESPONDER.md): the last key of the snapshot (before a team's
        // people), the update pages, the request list, a messages page and a card's thread, so taken out
        // first. Worked out from what a TS-built database already holds (a card's author answers it), so
        // it is filled there too: any value is taken out, and the Kotlin tests check what it says.
        "a read's responders, its last key" to Regex(""","responders":\[.*?\](?=\}$|,"people":\[)"""),
        // A channel's place in its project (migration 069): last on a project row, so taken out first.
        "a project row's position, its last key" to Regex(""","position":null(?=\})"""),
        // Permissions (spec/15): a channel or project says whether it is private, its last key, so taken out first.
        "a project row's or a group's private, its last key" to Regex(""","private":false(?=\})"""),
        // Channels and projects (spec/12): a channel names its group, and the snapshot lists the groups.
        "a project row's groupId, its last key" to Regex(""","groupId":null(?=\})"""),
        "the snapshot's groups" to Regex(""","groups":\[\](?=,"tags":)"""),
        // Pull requests on cards (migration 080): last on each update, after its secrets, so taken out first.
        "an update's prs, its last key" to Regex(""","prs":\[\](?=\})"""),
        // Secrets in a thread (migration 066): the secrets attached to a card, after its blocks, so
        // taken out first: last on each update, and per message last in the snapshot and a messages page.
        "an update's secrets, its last key" to Regex(""","secrets":\[\](?=\})"""),
        "the snapshot's messageSecrets, its last key" to Regex(""","messageSecrets":\{\}(?=\}$)"""),
        "a messages page's secrets, its last key" to Regex(""","secrets":\{\}(?=\}$)"""),
        // Blocks (migration 057): the blocks on a card, after its refs, so taken out before them.
        "an update's or a request's blocks, its last key" to Regex(""","blocks":\[\](?=\})"""),
        "the snapshot's messageBlocks, its last key" to Regex(""","messageBlocks":\{\}(?=\}$)"""),
        "a messages page's blocks, its last key" to Regex(""","blocks":\{\}(?=\}$)"""),
        // Card refs (migration 056): the cards a card points at, last on each update and request,
        // and per message (only the ones that have some) last in the snapshot and a messages page.
        "an update's or a request's refs, its last key" to Regex(""","refs":\[\](?=\})"""),
        "the snapshot's messageRefs, its last key" to Regex(""","messageRefs":\{\}(?=\}$)"""),
        "a messages page's refs, its last key" to Regex(""","refs":\{\}(?=\}$)"""),
    )

    /**
     * The bell's alerts for a card deleted in [seed] (`notifications.update_id` or `message_id`).
     * The TS server kept them; the Kotlin server's migration 082 wipes them with the card
     * (docs/DELETES.md), so a deleted card cannot show up in the bell. Those are the only
     * alerts taken out of what the TS server answered, and the unseen count drops by the
     * unseen ones among them. [all] is the TS server's whole `/api/notifications`.
     */
    private fun alertsOf(all: String, deleted: Set<String>): List<JsonElement> =
        Parity.json.parseToJsonElement(all).o["notifications"].arr.filter { isWiped(it, deleted) }

    private fun isWiped(alert: JsonElement, deleted: Set<String>): Boolean {
        fun key(name: String) = (alert.o[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return key("messageId") in deleted || (key("updateId") in deleted && key("messageId") == null && key("requestId") == null)
    }

    /**
     * A bell read the TS server recorded, with [wipedAlerts] taken out and its unseen count (on every
     * page) lowered by the unseen ones among them. Any other body as it was.
     */
    private fun withoutWiped(body: String, wipedAlerts: List<JsonElement>): String {
        if (wipedAlerts.isEmpty()) return body
        val parsed = bell(body) ?: return body
        val wipedIds = wipedAlerts.map { it.o["id"] }.toSet()
        val fields = LinkedHashMap<String, JsonElement>(parsed)
        fields["notifications"] = JsonArray(parsed["notifications"].arr.filter { it.o["id"] !in wipedIds })
        val unseen = (parsed["unseen"] as? JsonPrimitive)?.content?.toIntOrNull()
        if (unseen != null) fields["unseen"] = JsonPrimitive(unseen - wipedAlerts.count { it.o["seenAt"].let { seen -> seen == null || seen is JsonNull } })
        return JsonObject(fields).toString()
    }

    /** A bell read the server under test answered, formatted as [withoutWiped] formats; nothing taken out, so a leak still differs. */
    private fun reformatted(body: String, wipedAlerts: List<JsonElement>): String =
        if (wipedAlerts.isEmpty()) body else bell(body)?.toString() ?: body

    /** [body] parsed, when it is a bell read: `{seq, at, notifications, unseen}`. */
    private fun bell(body: String): JsonObject? {
        if (!body.contains("\"notifications\":[") || !body.contains("\"unseen\":")) return null
        val parsed = runCatching { Parity.json.parseToJsonElement(body) }.getOrNull() as? JsonObject ?: return null
        return parsed.takeIf { it["notifications"] is JsonArray && it["unseen"] is JsonPrimitive }
    }

    /**
     * An update page in last-activity order (migration 090). The TS server pages update cards newest
     * posted first; the Kotlin server pages them by when each last had something happen. So the TS
     * server's page is put in the order the server under test reads the same cards in, and a limited
     * page is cut from the TS server's full page, with the card tags, fields and apps of the cards it
     * then holds. Every card is still compared whole; the order itself is checked by the server's own
     * tests (CardActivityTest). A cursor is compared by the seq it ends in, the part both servers share.
     * Returns [want] and [got] as compared; any other read as it was.
     */
    private suspend fun inActivityOrder(path: String, want: String, got: String, recorded: List<Recorded>, reader: Device): Pair<String, String> {
        if (!Parity.kotlin) return want to got
        val wanted = updatePage(want) ?: return want to got
        val gotten = updatePage(got) ?: return want to got
        val (base, query) = path.substringBefore('?') to path.substringAfter('?', "").split('&').filter { it.isNotEmpty() }
        val limit = query.firstOrNull { it.startsWith("limit=") }?.substringAfter('=')?.toInt()
        val fullPath = query.filterNot { it.startsWith("limit=") }.let { if (it.isEmpty()) base else "$base?${it.joinToString("&")}" }
        val full = recorded.firstOrNull { it.path == fullPath }?.let { updatePage(it.body) } ?: fail("no full read recorded for $path")
        val order = updatePage(reader.get(if ('?' in fullPath) "$fullPath&limit=200" else "$fullPath?limit=200").bodyAsText())
            ?.get("updates").o["items"].arr.map { it.o["id"].s }
        val rank = order.withIndex().associate { (index, id) -> id to index }
        val sorted = full["updates"].o["items"].arr.sortedBy { rank[it.o["id"].s] ?: Int.MAX_VALUE }
        val kept = if (limit == null) sorted else sorted.take(limit)
        val hasMore = kept.size < sorted.size
        val keptIds = kept.map { it.o["id"].s }.toSet()
        val tsCursor = wanted["updates"].o["nextCursor"]
        val lastSeq = kept.lastOrNull()?.o?.get("seq")?.let { (it as JsonPrimitive).content }
        val cursor: JsonElement = when {
            !hasMore || lastSeq == null -> JsonNull
            tsCursor is JsonPrimitive && !tsCursor.isString -> JsonPrimitive(lastSeq.toLong())
            else -> JsonPrimitive(lastSeq)
        }
        val wantFields = LinkedHashMap<String, JsonElement>(wanted)
        wantFields["updates"] = JsonObject(wanted["updates"].o + mapOf("items" to JsonArray(kept), "nextCursor" to cursor, "hasMore" to JsonPrimitive(hasMore)))
        if (limit != null) {
            for (key in listOf("cardTags", "cardFields", "cardApps")) {
                val all = full[key] as? JsonArray ?: continue
                wantFields[key] = JsonArray(all.filter { row -> updateOf(row.o).let { it == null || it in keptIds } })
            }
        }
        val gotCursor = gotten["updates"].o["nextCursor"].str?.let { ACTIVITY_CURSOR.matchEntire(it)?.groupValues?.get(1) ?: it }
        val gotFields = LinkedHashMap<String, JsonElement>(gotten)
        gotFields["updates"] = JsonObject(gotten["updates"].o + ("nextCursor" to (gotCursor?.let { JsonPrimitive(it) } ?: JsonNull)))
        return JsonObject(wantFields).toString() to JsonObject(gotFields).toString()
    }

    /** The update a card tag, field or app is on: tags and fields name it as `updateId`, apps as `card: {kind, id}`. */
    private fun updateOf(row: JsonObject): String? =
        row["updateId"].str ?: (row["card"] as? JsonObject)?.takeIf { it["kind"].str == "update" }?.get("id").str

    /** [body] parsed, when it holds an update page: `{…, updates: {items, nextCursor, hasMore}, …}`. */
    private fun updatePage(body: String): JsonObject? {
        if (!body.contains("\"updates\":{\"items\":[")) return null
        val parsed = runCatching { Parity.json.parseToJsonElement(body) }.getOrNull() as? JsonObject ?: return null
        return parsed.takeIf { (it["updates"] as? JsonObject)?.get("items") is JsonArray }
    }

    /** `/api/devices` without the reader's own entry. */
    private fun withoutReader(body: String): String {
        if (!body.startsWith("{\"devices\":")) return body
        val parsed = Parity.json.parseToJsonElement(body).o
        val kept = parsed["devices"].arr.filter { it["name"].str != READER }
        return JsonObject(parsed + ("devices" to JsonArray(kept))).toString()
    }

    private companion object {
        const val READER = "parity-reader"
        const val READER_ENTRY = "#reader"
        /** The ids of the cards [seed] deleted, as a JSON list. */
        const val DELETED_ENTRY = "#deleted"
        /** The Kotlin server's update-page cursor, `<activityAt>.<seq>`. */
        val ACTIVITY_CURSOR = Regex("^[0-9]+\\.([0-9]+)$")
    }

    private fun excerpt(s: String, other: String): String {
        val i = s.zip(other).indexOfFirst { (x, y) -> x != y }.let { if (it < 0) minOf(s.length, other.length) else it }
        return s.substring(maxOf(0, i - 80), minOf(s.length, i + 120))
    }

    /**
     * Build a database with something of everything, through the TS server's own API. Returns the
     * reads to record, and the ids of the cards it deleted.
     */
    private suspend fun seed(): Pair<List<String>, List<String>> {
        val a = alpha
        val b = beta
        val main = Fixtures.project(a, "Main ${Parity.suffix()}")
        val other = Fixtures.project(b, "Other ${Parity.suffix()}")
        val archived = Fixtures.project(a, "Archived ${Parity.suffix()}")
        owner.patch("/api/projects/${archived.slug}", obj("status" to "archived"))
        owner.patch("/api/projects/${main.slug}", obj("pinned" to true, "theme" to obj("accent" to "#abc", "background" to "#101820")))
        owner.patch("/api/projects/${other.slug}", obj("board" to obj("columns" to arr(obj("title" to "Doing", "states" to arr("todo"))))))

        // Updates of every level, with media, embeds and apps.
        val image = Media.uploadPng(a, 1800, 1200)
        // A text file goes up as octet-stream: a text/plain PUT from no origin is refused by the CSRF rule.
        val notes = "plain notes".toByteArray()
        val reserved = Media.reserve(a, "notes.txt", "text/plain", notes.size)
        Media.put(reserved["upload_url"].s, notes, "application/octet-stream")
        val file = reserved["media_id"].s
        val u1 = Fixtures.update(main, a, "first **update**", obj("title" to "One", "level" to "success", "priority" to "high", "media_ids" to arr(image, file)))["id"].s
        val u2 = Fixtures.update(main, a, "second", obj("level" to "warn", "embeds" to arr(obj("type" to "github-comment", "data" to obj("username" to "octo", "body" to "hi", "url" to "https://github.com/x/y/issues/1")))))["id"].s
        val u3 = Fixtures.update(other, b, "on the other project", obj("level" to "error"))["id"].s
        val gone = Fixtures.update(main, a, "deleted soon")["id"].s
        owner.delete("/api/updates/$gone")
        a.ok("edit_update", obj("update_id" to u2, "body" to "second, edited"))
        owner.patch("/api/updates/$u1", obj("pinned" to true))
        val uri = "ui://parity-${Parity.suffix()}/board"
        a.ok("register_app", obj("uri" to uri, "name" to "Board", "html" to "<p>hi</p>"))
        a.ok("post_update", obj("project" to main.slug, "body" to "with an app", "apps" to arr(obj("app" to uri, "data" to obj("n" to 1), "title" to "B"))))

        // Cards: status, tags, fields, reactions, pins.
        owner.post("/api/cards/update/$u1/status", obj("status" to "in_progress"))
        owner.post("/api/cards/update/$u3/status", obj("status" to "todo"))
        owner.post("/api/cards/update/$u1/tags", obj("tag" to "Urgent", "create" to true))
        owner.post("/api/projects/${main.slug}/tags", obj("name" to "Later", "colour" to "rose"))
        owner.post("/api/cards/update/$u1/fields", obj("name" to "Branch", "value" to "main"))
        owner.post("/api/cards/update/$u2/reactions", obj("emoji" to "👍"))
        b.ok("react", obj("update_id" to u2, "emoji" to "👀"))

        // Messages: card threads, feed posts with replies, answers, a deleted one, acks.
        val m1 = Fixtures.message(a, obj("update_id" to u1, "body" to "on the card"))["id"].s
        val m2 = owner.post("/api/messages", obj("update" to u1, "body" to "owner on the card")).obj()["message"]["id"].s
        a.ok("post_message", obj("message_id" to m2, "body" to "answering the owner"))
        val post = owner.post("/api/messages", obj("project" to main.slug, "body" to "a feed post @${b.name}")).obj()["message"]["id"].s
        owner.post("/api/messages", obj("replyTo" to post, "body" to "a reply"))
        b.ok("post_message", obj("message_id" to post, "body" to "beta replies"))
        val doomed = owner.post("/api/messages", obj("project" to main.slug, "body" to "to delete")).obj()["message"]["id"].s
        owner.delete("/api/messages/$doomed")
        owner.post("/api/messages", obj("body" to "no project at all"))
        a.ok("acknowledge", obj("state" to "thinking", "message_id" to m2))
        owner.post("/api/cards/message/$post/status", obj("status" to "todo"))
        // In progress, for the summary's `working` list: an owner post an agent answered (the worker
        // is that agent), and one nobody answered ("An agent"), with a long first line to cut.
        owner.post("/api/cards/message/$post/status", obj("status" to "in_progress"))
        val lonely = owner.post("/api/messages", obj("project" to main.slug, "body" to "**${"a long task ".repeat(8)}**\nsecond line")).obj()["message"]["id"].s
        owner.post("/api/cards/message/$lonely/status", obj("status" to "in_progress"))
        owner.post("/api/messages/$m1/reactions", obj("emoji" to "✅"))

        // Requests: pending of every kind (held calls are let go, the requests stay), and settled ones.
        val picture = Media.uploadPng(a, 300, 200)
        val asks = listOf(
            obj("kind" to "confirm", "question" to "Ship it?", "default" to "true"),
            obj("kind" to "text", "question" to "Name?", "placeholder" to "a name", "min" to 2),
            obj("kind" to "buttons", "question" to "Which?", "options" to arr("A", "B")),
            obj("kind" to "choice", "question" to "Colour?", "options" to arr("Red", "Blue"), "option_media" to obj("Red" to picture)),
            obj("kind" to "multi_choice", "question" to "Some?", "options" to arr("x", "y", "z"), "max" to 2),
            obj("kind" to "form", "question" to "Note?", "options" to arr("Send", "Skip"), "label" to "Note", "update" to u1),
        )
        val scope = CoroutineScope(Dispatchers.IO)
        for (args in asks) {
            scope.launch { withTimeoutOrNull(3.seconds) { a.tool("request_input", kotlinx.serialization.json.JsonObject(args + obj("project" to main.slug, "timeout_s" to 86400))) } }
        }
        val pending = eventually(what = "six pending requests") {
            owner.get("/api/snapshot/requests").obj()["requests"].arr.takeIf { it.size >= 6 }
        }
        val answered = pending.first { it["question"].s == "Which?" }["id"].s
        owner.post("/api/requests/$answered/answer", obj("value" to "B"))
        val dismissed = pending.first { it["question"].s == "Some?" }["id"].s
        owner.delete("/api/requests/$dismissed")
        owner.post("/api/messages", obj("request" to pending.first { it["question"].s == "Ship it?" }["id"].s, "body" to "why?"))

        // Devices and the bell.
        val phone = Device.signIn("Phone")
        phone.send(io.ktor.http.HttpMethod.Put, "/api/devices/current/apns", obj("token" to "abcdef", "environment" to "sandbox"))
        phone.send(io.ktor.http.HttpMethod.Put, "/api/devices/current/alert-projects", obj("projects" to arr(main.slug)))
        val first = owner.get("/api/notifications").obj()["notifications"].arr.last()["id"].s
        owner.post("/api/notifications/seen", obj("ids" to arr(first)))

        // Presence last, so it is still fresh when the other server reads it.
        val session = a.ok("register_session", obj("meta" to obj("host" to "box", "cwd" to "/w", "model" to "m")))["session_id"].s
        a.ok("heartbeat", obj("session_id" to session))

        eventually(timeout = 60.seconds, what = "media to finish processing") {
            // Every card's media, requests' too: a picture still pending when one server reads it
            // and ready when the other does is a race, not a difference.
            val updates = owner.get("/api/snapshot?limit=200").obj()["updates"]["items"].arr
            val requests = owner.get("/api/snapshot/requests").obj()["requests"].arr
            (updates + requests).flatMap { it["media"].arr }.takeIf { all -> all.none { it["status"].s == "pending" } }
        }

        return listOf(
            "/api/summary",
            "/api/snapshot",
            "/api/snapshot?limit=2",
            "/api/snapshot?project=${main.slug}",
            "/api/snapshot?project=${other.id}",
            "/api/snapshot?status=archived",
            "/api/snapshot?cursor=abc",
            "/api/snapshot?project=nope-${Parity.suffix()}",
            "/api/snapshot/updates",
            "/api/snapshot/updates?limit=1",
            "/api/snapshot/requests",
            "/api/snapshot/agents",
            "/api/messages",
            "/api/messages?project=${main.slug}",
            "/api/messages?update=$u1",
            "/api/messages?replyTo=$post",
            "/api/messages?limit=2",
            "/api/messages?limit=0",
            "/api/projects/${main.slug}/tags",
            "/api/projects/nope-x/tags",
            "/api/devices",
            "/api/notifications",
            "/api/notifications?unseen=true",
            "/api/notifications?limit=2",
        ) to listOf(gone, doomed)
    }
}
