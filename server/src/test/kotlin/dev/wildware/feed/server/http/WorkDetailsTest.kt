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
 * Details on work (migration 089, spec/16 §6, docs/WORK_DETAILS.md): size, due date and blockers,
 * loops refused, who may change them, the line when the last blocker closes, the tools, and deletes
 * taking the links with them.
 *
 * Runs on SQLite, and on Postgres when PG_TEST_URL names one ([Database.memory]).
 */
class WorkDetailsTest {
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

    /** Channels `web` (made by rover) and private `vault` (the owner and rover only); returns three todo posts in web. */
    private suspend fun Team.setUp(client: HttpClient): List<String> {
        client.tool(roverToken, "create_project", args("name" to "Web", "slug" to "web"))
        client.json(ownerKey, "POST", "/api/projects", """{"name":"Vault","slug":"vault"}""", status = 201)
        client.json(ownerKey, "PUT", "/api/projects/vault/access", """{"private":true}""")
        return listOf("Card A", "Card B", "Card C").map { post("web", it) }
    }

    private suspend fun Team.post(channel: String, body: String, status: String? = "todo"): String {
        client.json(ownerKey, "POST", "/api/messages", """{"project":"$channel","body":"$body"}""", status = 201)
        return latestMessage().also { if (status != null) client.json(ownerKey, "POST", "/api/cards/message/$it/status", """{"status":"$status"}""") }
    }

    private fun ref(kind: String, id: String) = buildJsonObject { put("kind", kind); put("id", id) }
    private fun refs(vararg ids: String) = JsonArray(ids.map { ref("message", it) })
    private fun ids(list: JsonElement?): List<String> = list!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
    private fun JsonObject.int(key: String): Int? = this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content?.toInt()
    private fun JsonObject.str(key: String): String? = this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content
    private fun JsonObject.bool(key: String): Boolean = this[key]!!.jsonPrimitive.content.toBoolean()
    private fun Team.count(sql: String, vararg args: Any?): Long = app.db.one(sql, *args) { it.getLong(1) }!!

    @Test
    fun `the owner sets a size a due date and a blocker then clears them`() = withTeam { client ->
        val (a, b, _) = setUp(client)
        val events = mutableListOf<AppEvent>()
        val stop = app.bus.subscribe { events += it }
        val set = client.json(ownerKey, "POST", "/api/cards/message/$a/work", """{"size":5,"due":"2026-03-31","add":[{"kind":"message","id":"$b"}]}""")
        stop()
        assertEquals(5, set.int("size"))
        assertEquals("2026-03-31", set.str("due"))
        assertEquals(listOf(b), ids(set["blockedBy"]))
        assertEquals("Card B", set["blockedBy"]!!.jsonArray.single().jsonObject.str("title"))
        assertTrue(set["blockedBy"]!!.jsonArray.single().jsonObject.bool("open"))
        assertEquals(1, set.int("openBlockers"))
        assertFalse(set.bool("ready"))
        // Both ends hear it, filtered by their channel like any event.
        val told = events.filter { it.type == "card.work" }.map { it.payload["card"]!!.jsonObject.str("id") }.toSet()
        assertEquals(setOf(a, b), told)

        // The other end says what it blocks; the list for the feed has both.
        val other = client.json(ownerKey, "GET", "/api/cards/message/$b/work")
        assertEquals(listOf(a), ids(other["blocks"]))
        assertTrue(other.bool("ready"))
        val all = client.json(ownerKey, "GET", "/api/work")
        assertEquals(setOf(a, b), all["details"]!!.jsonArray.map { it.jsonObject["card"]!!.jsonObject.str("id") }.toSet())
        assertEquals(listOf(1, 2, 3, 5, 8, 13), all["sizes"]!!.jsonArray.map { it.jsonPrimitive.content.toInt() })

        // A key left out keeps its value; null clears it. Removing the link makes it ready.
        val cleared = client.json(ownerKey, "POST", "/api/cards/message/$a/work", """{"size":null,"remove":[{"kind":"message","id":"$b"}]}""")
        assertNull(cleared.int("size"))
        assertEquals("2026-03-31", cleared.str("due"))
        assertTrue(cleared["blockedBy"]!!.jsonArray.isEmpty())
        assertTrue(cleared.bool("ready"))
        client.json(ownerKey, "POST", "/api/cards/message/$a/work", """{"due":null}""")
        assertEquals(0L, count("SELECT count(*) FROM card_work WHERE team_id = :team"))
        assertTrue(client.json(ownerKey, "GET", "/api/work")["details"]!!.jsonArray.isEmpty())
    }

    @Test
    fun `bad sizes dates and cards that are not work are refused`() = withTeam { client ->
        val (a, _, _) = setUp(client)
        for (bad in listOf("""{"size":4}""", """{"size":"5"}""", """{"due":"2026-02-30"}""", """{"due":"31/03/2026"}""", """{"due":"2026-03-31T10:00"}""")) {
            assertEquals(400, client.call(ownerKey, "POST", "/api/cards/message/$a/work", bad).status.value, bad)
        }
        val plain = post("web", "Just a thought", status = null)
        val notWork = client.call(ownerKey, "POST", "/api/cards/message/$plain/work", """{"size":3}""")
        assertEquals(400, notWork.status.value)
        assertContains(notWork.bodyAsText(), "not work yet")
        val notBlocker = client.call(ownerKey, "POST", "/api/cards/message/$a/work", """{"add":[{"kind":"message","id":"$plain"}]}""")
        assertEquals(400, notBlocker.status.value)
        assertContains(notBlocker.bodyAsText(), "is not work")
        assertEquals(404, client.call(ownerKey, "POST", "/api/cards/message/$a/work", """{"add":[{"kind":"message","id":"nope"}]}""").status.value)
        assertEquals(400, client.call(ownerKey, "POST", "/api/cards/request/$a/work", """{"size":3}""").status.value)
        assertEquals(0L, count("SELECT count(*) FROM card_dependencies WHERE team_id = :team"))
    }

    @Test
    fun `a card can't wait on itself nor make a loop`() = withTeam { client ->
        val (a, b, c) = setUp(client)
        val self = client.call(ownerKey, "POST", "/api/cards/message/$a/work", """{"add":[{"kind":"message","id":"$a"}]}""")
        assertEquals(400, self.status.value)
        assertContains(self.bodyAsText(), "can't depend on itself")
        client.json(ownerKey, "POST", "/api/cards/message/$a/work", """{"add":[{"kind":"message","id":"$b"}]}""")
        client.json(ownerKey, "POST", "/api/cards/message/$b/work", """{"add":[{"kind":"message","id":"$c"}]}""")
        // C waiting on A would close the loop A -> B -> C -> A.
        val loop = client.call(ownerKey, "POST", "/api/cards/message/$c/work", """{"add":[{"kind":"message","id":"$a"}]}""")
        assertEquals(400, loop.status.value)
        assertContains(loop.bodyAsText(), "that would make a loop")
        assertContains(loop.bodyAsText(), "Card A")
        // A direct one too, over MCP.
        val direct = client.tool(roverToken, "set_status", args("message_id" to b, "depends_on" to refs(a)))
        assertEquals("invalid_argument", direct.error(), direct.toString())
        assertEquals(2L, count("SELECT count(*) FROM card_dependencies WHERE team_id = :team"))
        // Linking the same pair twice changes nothing.
        client.json(ownerKey, "POST", "/api/cards/message/$a/work", """{"add":[{"kind":"message","id":"$b"}]}""")
        assertEquals(2L, count("SELECT count(*) FROM card_dependencies WHERE team_id = :team"))
    }

    @Test
    fun `only Post on the channel may change details and hidden blockers still count`() = withTeam { client ->
        val (a, b, _) = setUp(client)
        val secret = post("vault", "Secret card")
        // Sam may only read web: reading is fine, changing is not.
        client.json(ownerKey, "PUT", "/api/projects/web/access/member/${sam.id}", """{"level":"read"}""")
        client.json(samKey, "GET", "/api/cards/message/$a/work")
        assertEquals(403, client.call(samKey, "POST", "/api/cards/message/$a/work", """{"size":3}""").status.value)
        // Rin may post in web but can't see the vault: its card is not there for her.
        val hidden = client.call(rinKey, "POST", "/api/cards/message/$a/work", """{"add":[{"kind":"message","id":"$secret"}]}""")
        assertEquals(404, hidden.status.value)
        assertEquals(404, client.call(rinKey, "GET", "/api/cards/message/$secret/work").status.value)
        // The owner links it: Rin sees no title from the vault, but A is still not ready.
        client.json(ownerKey, "POST", "/api/cards/message/$a/work", """{"add":[{"kind":"message","id":"$secret"},{"kind":"message","id":"$b"}]}""")
        val seen = client.json(rinKey, "GET", "/api/cards/message/$a/work")
        assertEquals(listOf(b), ids(seen["blockedBy"]))
        assertEquals(2, seen.int("openBlockers"))
        assertFalse(client.json(rinKey, "GET", "/api/work").toString().contains("Secret card"))
        // An agent with no access to the vault can't link it either; one with Post on web sizes A.
        assertEquals("not_found", client.tool(scoutToken, "set_status", args("message_id" to b, "depends_on" to refs(secret))).error())
        val sized = client.tool(scoutToken, "set_status", args("message_id" to a, "size" to JsonPrimitive(8)))
        assertNull(sized.error(), sized.toString())
        assertEquals(8, sized.data()["work"]!!.jsonObject.int("size"))
        // An agent that may only read web can't.
        client.json(ownerKey, "PUT", "/api/projects/web/access/agent/${scout.id}", """{"level":"read"}""")
        assertEquals("forbidden", client.tool(scoutToken, "set_status", args("message_id" to a, "size" to JsonPrimitive(3))).error())
    }

    @Test
    fun `agents set details with set_status and list_work says what is ready`() = withTeam { client ->
        val (a, b, c) = setUp(client)
        val nothing = client.tool(roverToken, "set_status", args("message_id" to a))
        assertEquals("invalid_argument", nothing.error(), nothing.toString())
        val set = client.tool(roverToken, "set_status", args(
            "message_id" to a, "size" to JsonPrimitive(3), "due" to "2026-04-01", "depends_on" to refs(b, c),
        ))
        assertNull(set.error(), set.toString())
        val work = set.data()["work"]!!.jsonObject
        assertEquals(listOf(b, c), ids(work["blocked_by"]))
        assertEquals(2, work.int("open_blockers"))
        assertFalse(work.bool("ready"))
        // The state is untouched when status is left out.
        assertEquals("todo", set.data().str("status"))

        val listed = client.tool(roverToken, "list_work", JsonObject(emptyMap())).data()["work"]!!.jsonArray.map { it.jsonObject }
        val itemA = listed.single { it.str("id") == a }
        assertEquals(3, itemA.int("size"))
        assertEquals("2026-04-01", itemA.str("due"))
        assertEquals(listOf(b, c), ids(itemA["blocked_by"]))
        assertFalse(itemA["blocked_by"]!!.jsonArray.first().jsonObject.bool("done"))
        assertFalse(itemA.bool("ready"))
        assertEquals(listOf(a), ids(listed.single { it.str("id") == b }["blocks"]))
        assertNull(listed.single { it.str("id") == b }["size"])

        // ready: true leaves out A until both are done.
        suspend fun ready() = ids(client.tool(roverToken, "list_work", args("ready" to JsonPrimitive(true))).data()["work"]).toSet()
        assertEquals(setOf(b, c), ready())
        client.tool(roverToken, "set_status", args("message_id" to b, "status" to "done"))
        assertEquals(setOf(b, c), ready())
        client.tool(roverToken, "set_status", args("message_id" to c, "status" to "cancelled"))
        assertEquals(setOf(a, b, c), ready())

        // The thread read carries them; removing a link works over MCP too.
        val card = client.tool(roverToken, "get_messages", args("message_id" to a)).data()["thread"]!!.jsonObject["card"]!!.jsonObject
        assertEquals(3, card["work"]!!.jsonObject.int("size"))
        val removed = client.tool(roverToken, "set_status", args("message_id" to a, "remove_depends_on" to refs(b))).data()
        assertEquals(listOf(c), ids(removed["work"]!!.jsonObject["blocked_by"]))
    }

    @Test
    fun `the last blocker done tells the card's agents and people in its thread`() = withTeam { client ->
        setUp(client)
        client.tool(scoutToken, "subscribe", args("channel" to "web"))
        fun update(r: JsonObject) = r.data()["update"]!!.jsonObject.str("id")!!
        // Rover posts the page (so it handles that thread) and gives it to Sam; scout posts what it waits on.
        val page = update(client.tool(roverToken, "post_update", args("channel" to "web", "title" to "Build the page", "body" to "Then ship it.", "assignees" to listOf("Sam"))))
        val api = update(client.tool(scoutToken, "post_update", args("channel" to "web", "title" to "Ship the API", "body" to "First.", "status" to "todo")))
        val copy = update(client.tool(scoutToken, "post_update", args("channel" to "web", "title" to "Write the copy", "body" to "Also first.", "status" to "todo")))
        val linked = client.tool(roverToken, "set_status", args("update_id" to page, "depends_on" to JsonArray(listOf(ref("update", api), ref("update", copy)))))
        assertNull(linked.error(), linked.toString())
        val lines = { count("SELECT count(*) FROM messages WHERE team_id = :team AND update_id = ? AND source = 'status'", page) }

        // One of two done: still waiting, so no line.
        client.tool(scoutToken, "set_status", args("update_id" to api, "status" to "done"))
        assertEquals(0L, lines())
        val before = Viewer.with(Viewer.agent(rover.id)) { app.work.unread(rover.id, 50) }.map { it.id }.toSet()
        client.tool(scoutToken, "set_status", args("update_id" to copy, "status" to "done"))
        assertEquals(1L, lines())
        val heard = Viewer.with(Viewer.agent(rover.id)) { app.work.unread(rover.id, 50) }.filter { it.id !in before }
        val line = heard.single()
        assertEquals(Messages.STATUS_LINE, line.source)
        assertTrue(line.body.startsWith("Write the copy, the last card this was waiting on, is done"), line.body)
        assertContains(line.body, "@rover: Build the page is unblocked and ready to pick up (Sam, it is yours).")
        // The line is the server's own, not the mover's; scout isn't on the page, and nobody's bell rings.
        assertEquals(Messages.HUMAN, line.author)
        assertFalse(line.body.contains("@scout"), line.body)
        assertTrue(client.json(samKey, "GET", "/api/notifications")["notifications"]!!.jsonArray.none { it.jsonObject.str("messageId") == line.id })

        // Opened again then closed again: the card was told already, so no second line.
        client.json(ownerKey, "POST", "/api/cards/update/$copy/status", """{"status":"todo"}""")
        assertFalse(page in ids(client.tool(roverToken, "list_work", args("ready" to JsonPrimitive(true))).data()["work"]))
        client.json(ownerKey, "POST", "/api/cards/update/$copy/status", """{"status":"cancelled"}""")
        assertEquals(1L, lines())
        // A new blocker makes it wait again, so closing that one tells it again.
        val tests = update(client.tool(scoutToken, "post_update", args("channel" to "web", "title" to "Write the tests", "body" to "Then.", "status" to "todo")))
        client.tool(roverToken, "set_status", args("update_id" to page, "depends_on" to JsonArray(listOf(ref("update", tests)))))
        client.json(ownerKey, "POST", "/api/cards/update/$tests/status", """{"status":"cancelled"}""")
        assertEquals(2L, lines())
        assertTrue(app.db.one("SELECT body FROM messages WHERE team_id = :team AND update_id = ? AND source = 'status' ORDER BY seq DESC LIMIT 1", page) { it.getString(1) }!!
            .startsWith("Write the tests, the last card this was waiting on, was cancelled"))
        // But a card already done is never told.
        val more = update(client.tool(scoutToken, "post_update", args("channel" to "web", "title" to "One more", "body" to "Later.", "status" to "todo")))
        client.tool(roverToken, "set_status", args("update_id" to page, "depends_on" to JsonArray(listOf(ref("update", more)))))
        client.json(samKey, "POST", "/api/cards/update/$page/status", """{"status":"done"}""")
        val after = lines()
        client.tool(scoutToken, "set_status", args("update_id" to more, "status" to "done"))
        assertEquals(after, lines())
    }

    @Test
    fun `the ready line names a blocker only where everyone can read it`() = withTeam { client ->
        setUp(client)
        fun update(r: JsonObject) = r.data()["update"]!!.jsonObject.str("id")!!
        val page = update(client.tool(roverToken, "post_update", args("channel" to "web", "title" to "Build the page", "body" to "Then ship it.", "assignees" to listOf("Sam"))))
        val secret = post("vault", "Secret card")
        client.json(ownerKey, "POST", "/api/cards/update/$page/work", """{"add":[{"kind":"message","id":"$secret"}]}""")
        client.json(ownerKey, "POST", "/api/cards/message/$secret/status", """{"status":"done"}""")
        val body = app.db.one("SELECT body FROM messages WHERE team_id = :team AND update_id = ? AND source = 'status'", page) { it.getString(1) }!!
        // Sam reads web but not the vault, so the vault card's title stays out of web.
        assertTrue(body.startsWith("The last card this was waiting on is done"), body)
        assertFalse(body.contains("Secret"), body)
        assertContains(body, "Build the page is unblocked")
    }

    @Test
    fun `a refused set_status changes nothing`() = withTeam { client ->
        val (a, b, c) = setUp(client)
        val plain = post("web", "Just a thought", status = null)
        fun status(id: String) = app.db.one("SELECT status FROM messages WHERE team_id = :team AND id = ?", id) { it.getString(1) }
        // A bad size with a status: the card is not marked.
        val badSize = client.tool(roverToken, "set_status", args("message_id" to plain, "status" to "todo", "size" to JsonPrimitive(4)))
        assertEquals("invalid_argument", badSize.error(), badSize.toString())
        assertNull(status(plain))
        // Unmarking with details is refused before the mark comes off.
        client.tool(roverToken, "set_status", args("message_id" to a, "size" to JsonPrimitive(3)))
        val unmark = client.tool(roverToken, "set_status", args("message_id" to a, "status" to JsonNull, "size" to JsonPrimitive(5)))
        assertEquals("invalid_argument", unmark.error(), unmark.toString())
        assertEquals("todo", status(a))
        assertEquals(3L, count("SELECT size FROM card_work WHERE team_id = :team AND card_id = ?", a))
        // B waits on A, so A can't wait on B: C, given first, is not kept, and the status doesn't move.
        client.tool(roverToken, "set_status", args("message_id" to b, "depends_on" to refs(a)))
        val loop = client.tool(roverToken, "set_status", args("message_id" to a, "status" to "in_progress", "depends_on" to refs(c, b)))
        assertEquals("invalid_argument", loop.error(), loop.toString())
        assertContains(loop.toString(), "loop")
        assertEquals("todo", status(a))
        assertEquals(0L, count("SELECT count(*) FROM card_dependencies WHERE team_id = :team AND card_id = ?", a))
        // The same call without the loop does it all.
        val ok = client.tool(roverToken, "set_status", args("message_id" to a, "status" to "in_progress", "depends_on" to refs(c)))
        assertNull(ok.error(), ok.toString())
        assertEquals("in_progress", status(a))
        assertEquals("in_progress", ok.data().str("status"))
        assertEquals(listOf(c), ids(ok.data()["work"]!!.jsonObject["blocked_by"]))
    }

    @Test
    fun `taking off unmarking or deleting the last open blocker tells the card`() = withTeam { client ->
        val (_, b, c) = setUp(client)
        val d = post("web", "Card D")
        fun update(r: JsonObject) = r.data()["update"]!!.jsonObject.str("id")!!
        val page = update(client.tool(roverToken, "post_update", args("channel" to "web", "title" to "Build the page", "body" to "Then ship it.", "assignees" to listOf("Sam"))))
        val lines = { count("SELECT count(*) FROM messages WHERE team_id = :team AND update_id = ? AND source = 'status'", page) }
        fun last() = app.db.one("SELECT body FROM messages WHERE team_id = :team AND update_id = ? AND source = 'status' ORDER BY seq DESC LIMIT 1", page) { it.getString(1) }!!
        suspend fun link(id: String) = client.json(ownerKey, "POST", "/api/cards/update/$page/work", """{"add":[{"kind":"message","id":"$id"}]}""")

        // Taken off while another is open: still waiting. Taken off the last: ready.
        link(b); link(c)
        client.json(ownerKey, "POST", "/api/cards/update/$page/work", """{"remove":[{"kind":"message","id":"$b"}]}""")
        assertEquals(0L, lines())
        client.json(ownerKey, "POST", "/api/cards/update/$page/work", """{"remove":[{"kind":"message","id":"$c"}]}""")
        assertEquals(1L, lines())
        assertTrue(last().startsWith("Card C, the last card this was waiting on, was taken off the cards it waits on"), last())

        // The work mark taken off the last one.
        link(d)
        client.json(ownerKey, "POST", "/api/cards/message/$d/status", """{"status":null}""")
        assertEquals(2L, lines())
        assertContains(last(), "is no longer work")

        // The last one deleted.
        val e = post("web", "Card E")
        link(e)
        assertEquals(200, client.call(ownerKey, "DELETE", "/api/messages/$e").status.value)
        assertEquals(3L, lines())
        assertContains(last(), "was deleted")

        // A blocker already closed taken off or deleted changes nothing.
        val f = post("web", "Card F")
        link(f)
        client.json(ownerKey, "POST", "/api/cards/message/$f/status", """{"status":"done"}""")
        assertEquals(4L, lines())
        client.json(ownerKey, "POST", "/api/cards/update/$page/work", """{"remove":[{"kind":"message","id":"$f"}]}""")
        val g = post("web", "Card G", status = "done")
        link(g)
        client.call(ownerKey, "DELETE", "/api/messages/$g")
        assertEquals(4L, lines())
    }

    @Test
    fun `nobody to tell leaves no line`() = withTeam { client ->
        val (a, b, _) = setUp(client)
        // Owner posts with no assignee and no agent handling them.
        client.json(ownerKey, "POST", "/api/cards/message/$a/work", """{"add":[{"kind":"message","id":"$b"}]}""")
        client.json(ownerKey, "POST", "/api/cards/message/$b/status", """{"status":"done"}""")
        assertEquals(0L, count("SELECT count(*) FROM messages WHERE team_id = :team AND source = 'status'"))
        assertTrue(client.json(ownerKey, "GET", "/api/cards/message/$a/work").bool("ready"))
    }

    @Test
    fun `deleting a card takes its details and its links both ways`() = withTeam { client ->
        val (a, b, c) = setUp(client)
        client.json(ownerKey, "POST", "/api/cards/message/$a/work", """{"add":[{"kind":"message","id":"$b"}]}""")
        client.json(ownerKey, "POST", "/api/cards/message/$b/work", """{"size":2,"add":[{"kind":"message","id":"$c"}]}""")
        val events = mutableListOf<AppEvent>()
        val stop = app.bus.subscribe { events += it }
        val deleted = client.call(ownerKey, "DELETE", "/api/messages/$b")
        stop()
        assertTrue(deleted.status.value in 200..299, deleted.bodyAsText())
        // The cards it was linked to hear it, so the apps drop the link; the deleted one doesn't.
        assertEquals(setOf(a, c), events.filter { it.type == "card.work" }.map { it.payload["card"]!!.jsonObject.str("id") }.toSet())
        assertEquals(0L, count("SELECT count(*) FROM card_dependencies WHERE team_id = :team"))
        assertEquals(0L, count("SELECT count(*) FROM card_work WHERE team_id = :team"))
        val left = client.json(ownerKey, "GET", "/api/cards/message/$a/work")
        assertTrue(left["blockedBy"]!!.jsonArray.isEmpty())
        assertTrue(left.bool("ready"))
        assertTrue(client.json(ownerKey, "GET", "/api/work")["details"]!!.jsonArray.isEmpty())
        assertEquals(404, client.call(ownerKey, "GET", "/api/cards/message/$b/work").status.value)
    }

    @Test
    fun `work search finds work cards by words for the picker`() = withTeam { client ->
        setUp(client)
        post("web", "Plain note", status = null)
        val found = client.json(ownerKey, "GET", "/api/work?q=card%20b")["work"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("Card B"), found.map { it.str("title") })
        assertEquals("todo", found.single().str("status"))
        assertTrue(client.json(ownerKey, "GET", "/api/work?q=plain")["work"]!!.jsonArray.isEmpty())
        // Wildcards are words, not patterns.
        assertTrue(client.json(ownerKey, "GET", "/api/work?q=%25")["work"]!!.jsonArray.isEmpty())
        assertEquals(3, client.json(ownerKey, "GET", "/api/work?q=card&limit=5")["work"]!!.jsonArray.size)
    }
}
