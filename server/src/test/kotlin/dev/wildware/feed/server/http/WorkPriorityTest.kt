package dev.wildware.feed.server.http

import dev.wildware.feed.server.App
import dev.wildware.feed.server.Config
import dev.wildware.feed.server.auth.Passwords
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.db.Viewer
import dev.wildware.feed.server.domain.Agents
import dev.wildware.feed.server.domain.Messages
import dev.wildware.feed.server.domain.People
import dev.wildware.feed.server.domain.feed
import dev.wildware.feed.server.events.AppEvent
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Priority on work (migration 093, docs/WORK_DETAILS.md): set and cleared through set_status and the
 * owner's endpoint, list_work sorted by it, filtered on it, and paged with a cursor.
 */
class WorkPriorityTest {
    private fun config(dir: String) = Config(
        dataDir = dir, adminPasswordHash = Passwords.hash("owner password"), sessionSecret = "s".repeat(32), tokenSecret = "t".repeat(32),
        publicBaseUrl = "http://127.0.0.1", maxImageBytes = 1_000_000, maxVideoBytes = 1_000_000, maxFileBytes = 1_000_000, holdSeconds = 1,
        apns = null, port = 0, host = "127.0.0.1", origin = "http://127.0.0.1",
    )

    /** The founder, two members, two agents (rover and scout), and a key for each person. */
    private class Team(val app: App) {
        val owner: People.Person = app.people.find(People.FOUNDER)!!
        val ownerKey = app.devices.mint("Owner phone").second
        val sam = join(People.Role.MEMBER, "Sam")
        val samKey = app.devices.mint("Sam phone", sam.id).second
        val rin = join(People.Role.MEMBER, "Rin")
        val rinKey = app.devices.mint("Rin phone", rin.id).second
        val rover: Agents.Agent
        val roverToken: String
        val scout: Agents.Agent
        val scoutToken: String
        lateinit var client: HttpClient

        init {
            app.agents.mint("rover").let { (a, t) -> rover = a; roverToken = t }
            app.agents.mint("scout").let { (a, t) -> scout = a; scoutToken = t }
        }

        private fun join(role: People.Role, name: String): People.Person {
            val (_, token) = app.people.invite(app.people.find(People.FOUNDER)!!, role, "${name.lowercase()}@example.test")
            return app.people.accept(token, name, "${name.lowercase()}@example.test", "password for $name")
        }
    }

    private fun withTeam(block: suspend Team.(HttpClient) -> Unit) {
        val dir = Files.createTempDirectory("work-details").toFile()
        val app = App(config(dir.path), Database.memory())
        try {
            testApplication {
                application { feed(app) }
                Team(app).also { it.client = client }.block(client)
            }
        } finally {
            app.close()
            dir.deleteRecursively()
        }
    }

    private suspend fun HttpClient.call(key: String, method: String, path: String, body: String? = null): HttpResponse = request(path) {
        this.method = HttpMethod.parse(method)
        header("Authorization", "Bearer $key")
        header("Accept", "application/json, text/event-stream")
        if (body != null) {
            header("Content-Type", "application/json")
            setBody(body)
        }
    }

    private suspend fun HttpClient.json(key: String, method: String, path: String, body: String? = null, status: Int = 200): JsonObject {
        val r = call(key, method, path, body)
        val text = r.bodyAsText()
        assertEquals(status, r.status.value, "$method $path: $text")
        return Wire.json.parseToJsonElement(text).jsonObject
    }

    private suspend fun HttpClient.tool(token: String, name: String, args: JsonObject): JsonObject {
        val r = call(
            token, "POST", "/mcp",
            buildJsonObject {
                put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
                put("params", buildJsonObject { put("name", name); put("arguments", args) })
            }.toString(),
        )
        return Wire.json.parseToJsonElement(r.bodyAsText()).jsonObject["result"]!!.jsonObject
    }

    private fun JsonObject.error(): String? = this["structuredContent"]?.jsonObject?.get("error")?.jsonPrimitive?.content
    private fun JsonObject.data(): JsonObject = this["structuredContent"]!!.jsonObject

    private fun args(vararg pairs: Pair<String, Any>) = buildJsonObject {
        for ((k, v) in pairs) when (v) {
            is String -> put(k, v)
            is JsonElement -> put(k, v)
            is List<*> -> put(k, JsonArray(v.map { JsonPrimitive(it as String) }))
        }
    }

    private fun names(list: JsonElement?): List<String> = list!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }

    private fun Team.latestMessage(): String = app.db.one("SELECT id FROM messages WHERE team_id = :team ORDER BY seq DESC LIMIT 1") { it.getString(1) }!!

    private fun Team.count(sql: String, vararg args: Any?): Long = app.db.one(sql, *args) { it.getLong(1) }!!
    private fun JsonObject.str(key: String): String? = this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content
    private fun ids(list: JsonElement?): List<String> = list!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }

    private suspend fun Team.post(body: String, status: String? = "todo"): String {
        client.json(ownerKey, "POST", "/api/messages", """{"project":"web","body":"$body"}""", status = 201)
        return latestMessage().also { if (status != null) client.json(ownerKey, "POST", "/api/cards/message/$it/status", """{"status":"$status"}""") }
    }

    private suspend fun Team.setUp(client: HttpClient) {
        client.tool(roverToken, "create_project", args("name" to "Web", "slug" to "web"))
    }

    private suspend fun Team.mark(id: String, priority: String?, due: String? = null) {
        val a = buildJsonObject {
            put("message_id", id)
            put("priority", priority?.let(::JsonPrimitive) ?: JsonNull)
            if (due != null) put("due", due)
        }
        val r = client.tool(roverToken, "set_status", a)
        assertNull(r.error(), r.toString())
    }

    private suspend fun Team.list(vararg pairs: Pair<String, Any>): JsonObject = client.tool(roverToken, "list_work", args(*pairs)).data()

    /** Every page of one query, following next_cursor; the ids in order, and how many pages it took. */
    private suspend fun Team.walk(limit: Int, vararg pairs: Pair<String, Any>): Pair<List<String>, Int> {
        val out = mutableListOf<String>()
        var cursor: String? = null
        var pages = 0
        while (true) {
            val extra: List<Pair<String, Any>> = if (cursor == null) pairs.toList() else pairs.toList() + ("cursor" to cursor)
            val page = list("limit" to JsonPrimitive(limit), *extra.toTypedArray())
            pages++
            out += ids(page["work"])
            cursor = page["next_cursor"]!!.takeIf { it !is JsonNull }?.jsonPrimitive?.content
            if (cursor == null) return out to pages
            assertTrue(pages < 50, "paging does not end")
        }
    }

    @Test
    fun `priority is set cleared and refused through set_status and the owner endpoint`() = withTeam { client ->
        setUp(client)
        val a = post("Card A")
        mark(a, "high")
        assertEquals("high", client.json(ownerKey, "GET", "/api/cards/message/$a/work").str("priority"))
        assertEquals("high", client.json(ownerKey, "GET", "/api/work")["details"]!!.jsonArray.single().jsonObject.str("priority"))
        assertEquals("high", list()["work"]!!.jsonArray.single().jsonObject.str("priority"))
        assertEquals(listOf("urgent", "high", "medium", "low"), client.json(ownerKey, "GET", "/api/work")["priorities"]!!.jsonArray.map { it.jsonPrimitive.content })

        // The owner sets it too, and null clears it; a card with nothing else left has no details row.
        assertEquals("urgent", client.json(ownerKey, "POST", "/api/cards/message/$a/work", """{"priority":"urgent"}""").str("priority"))
        assertNull(client.json(ownerKey, "POST", "/api/cards/message/$a/work", """{"priority":null}""").str("priority"))
        assertEquals(0L, count("SELECT count(*) FROM card_work WHERE team_id = :team"))
        assertTrue(list()["work"]!!.jsonArray.single().jsonObject["priority"] == null)

        // A bad word is refused, naming the four; the card is as it was.
        for (bad in listOf("""{"priority":"critical"}""", """{"priority":3}""", """{"priority":""}""")) {
            val r = client.call(ownerKey, "POST", "/api/cards/message/$a/work", bad)
            assertEquals(400, r.status.value, bad)
        }
        val refused = client.tool(roverToken, "set_status", args("message_id" to a, "priority" to "soon"))
        assertContains(refused.toString(), "expected one of \\\"urgent\\\"|\\\"high\\\"|\\\"medium\\\"|\\\"low")
        assertEquals(0L, count("SELECT count(*) FROM card_work WHERE team_id = :team"))
    }

    @Test
    fun `status and priority are checked whole and a card that is not work takes none`() = withTeam { client ->
        setUp(client)
        val a = post("Card A")
        val bad = client.tool(roverToken, "set_status", args("message_id" to a, "status" to "done", "priority" to "soon"))
        assertContains(bad.toString(), "priority")
        assertEquals("todo", app.db.one("SELECT status FROM messages WHERE team_id = :team AND id = ?", a) { it.getString(1) })
        val both = client.tool(roverToken, "set_status", args("message_id" to a, "status" to "in_progress", "priority" to "low"))
        assertNull(both.error())
        assertEquals("in_progress", app.db.one("SELECT status FROM messages WHERE team_id = :team AND id = ?", a) { it.getString(1) })
        assertEquals("low", both.data()["work"]!!.jsonObject.str("priority"))
        val plain = post("Just a thought", status = null)
        assertContains(client.tool(roverToken, "set_status", args("message_id" to plain, "priority" to "high")).toString(), "not work yet")
        val unmark = client.tool(roverToken, "set_status", buildJsonObject { put("message_id", a); put("status", JsonNull); put("priority", "high") })
        assertContains(unmark.toString(), "unmark it alone")
    }

    @Test
    fun `list_work sorts urgent first none last then due then age`() = withTeam { client ->
        setUp(client)
        val none1 = post("none oldest")
        val low = post("low")
        val urgentLate = post("urgent late due")
        val urgentSoon = post("urgent soon due")
        val urgentNoDue1 = post("urgent no due first")
        val urgentNoDue2 = post("urgent no due second")
        val high = post("high")
        val medium = post("medium")
        val none2 = post("none newest")
        mark(low, "low"); mark(urgentLate, "urgent", "2026-09-01"); mark(urgentSoon, "urgent", "2026-03-01")
        mark(urgentNoDue1, "urgent"); mark(urgentNoDue2, "urgent"); mark(high, "high"); mark(medium, "medium")
        val sorted = ids(list("sort" to "priority")["work"])
        assertEquals(listOf(urgentSoon, urgentLate, urgentNoDue1, urgentNoDue2, high, medium, low, none1, none2), sorted)
        // The default order is still the newest movement first.
        assertEquals(sorted.toSet(), ids(list()["work"]).toSet())
        assertEquals(listOf(urgentSoon, urgentLate), ids(list("sort" to "priority", "priority" to listOf("urgent"), "limit" to JsonPrimitive(2))["work"]))
        assertEquals(listOf(none1, none2), ids(list("sort" to "priority", "priority" to listOf("none"))["work"]))
        assertEquals(listOf(high, low, none1, none2), ids(list("sort" to "priority", "priority" to listOf("high", "low", "none"))["work"]))
        // An empty priority list keeps nothing, as an empty status list does.
        assertEquals(emptyList(), ids(list("priority" to emptyList<String>())["work"]))
        assertEquals(emptyList(), ids(list("sort" to "priority", "priority" to emptyList<String>())["work"]))
        assertEquals("urgent", list("sort" to "priority")["work"]!!.jsonArray.first().jsonObject.str("priority"))
        assertContains(client.tool(roverToken, "list_work", args("priority" to listOf("soon"))).toString(), "expected one of")
        assertContains(client.tool(roverToken, "list_work", args("sort" to "random")).toString(), "expected one of")
    }

    @Test
    fun `paging walks every card once in both sorts with filters and ready`() = withTeam { client ->
        setUp(client)
        val all = (1..11).map { post("Card $it") }
        val words = listOf("urgent", "high", "medium", "low", null)
        all.forEachIndexed { i, id -> if (words[i % 5] != null) mark(id, words[i % 5], if (i % 3 == 0) "2026-0${1 + i % 9}-15" else null) }
        // Card 1 waits on card 0, which is open: not ready.
        client.json(ownerKey, "POST", "/api/cards/message/${all[1]}/work", """{"add":[{"kind":"message","id":"${all[0]}"}]}""")

        val whole = ids(list("sort" to "priority")["work"])
        assertEquals(all.toSet(), whole.toSet())
        val (paged, pages) = walk(3, "sort" to "priority")
        assertEquals(whole, paged)
        assertEquals(4, pages)
        val (recent, _) = walk(4)
        assertEquals(ids(list()["work"]), recent)
        assertEquals(all.size, recent.toSet().size)

        val (readyPaged, readyPages) = walk(2, "sort" to "priority", "ready" to JsonPrimitive(true))
        assertEquals(whole - all[1], readyPaged)
        assertEquals(5, readyPages)
        val (readyRecent, _) = walk(3, "ready" to JsonPrimitive(true))
        assertEquals(10, readyRecent.size)
        assertFalse(all[1] in readyRecent)
        val (filtered, _) = walk(2, "sort" to "priority", "priority" to listOf("urgent", "none"))
        assertEquals(whole.filter { id -> words[all.indexOf(id) % 5].let { it == "urgent" || it == null } }, filtered)
        // A full page is not followed by an empty one: the end carries no cursor.
        val last = list("sort" to "priority", "limit" to JsonPrimitive(11))
        assertEquals(JsonNull, last["next_cursor"])
        assertNotNull(list("sort" to "priority", "limit" to JsonPrimitive(10))["next_cursor"]!!.takeIf { it !is JsonNull })
    }

    @Test
    fun `paging holds still while cards move and refuses bad cursors`() = withTeam { client ->
        setUp(client)
        val all = (1..6).map { post("Card $it") }
        all.forEachIndexed { i, id -> mark(id, listOf("urgent", "high")[i % 2]) }
        val first = list("sort" to "priority", "limit" to JsonPrimitive(2))
        val cursor = first["next_cursor"]!!.jsonPrimitive.content
        // A card already shown moves to the end: the cards after the cursor keep their places, and it is not shown again.
        val shown = ids(first["work"])
        mark(shown[0], "low")
        val rest = ids(list("sort" to "priority", "limit" to JsonPrimitive(50), "cursor" to cursor)["work"])
        assertEquals(all.toSet() - shown[1], rest.toSet())
        assertEquals(rest.size, rest.toSet().size)
        assertTrue(shown[1] !in rest)
        // Bad cursors: nonsense, damaged, and one from the other sort.
        for (bad in listOf("nonsense", "p", "pAAAA", "p" + "e30", "r" + cursor.drop(1))) {
            assertContains(client.tool(roverToken, "list_work", args("sort" to "priority", "cursor" to bad)).toString(), "cursor", message = bad)
        }
        assertContains(client.tool(roverToken, "list_work", args("cursor" to cursor)).toString(), "other sort")
    }
}
