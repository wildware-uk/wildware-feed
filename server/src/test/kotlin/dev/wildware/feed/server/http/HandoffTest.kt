package dev.wildware.feed.server.http

import dev.wildware.feed.server.App
import dev.wildware.feed.server.Config
import dev.wildware.feed.server.auth.Passwords
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.db.Viewer
import dev.wildware.feed.server.domain.Agents
import dev.wildware.feed.server.domain.Messages
import dev.wildware.feed.server.domain.People
import dev.wildware.feed.server.domain.Subscriptions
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
 * `handoff` moves a thread's follow and its assignment to another agent, and an agent that makes work
 * for someone else does not follow it.
 */
class HandoffTest {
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
        val dir = Files.createTempDirectory("handoff").toFile()
        val app = App(config(dir.path), Database.memory())
        try {
            testApplication {
                application { feed(app) }
                Team(app).block(client)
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
            is List<*> -> put(k, JsonArray(v.map { JsonPrimitive(it as String) }))
            is JsonElement -> put(k, v)
        }
    }


    private fun Team.following(agent: Agents.Agent, kind: String, id: String) =
        Subscriptions(app.db, app.clock).threadState(Subscriptions.agent(agent.id), Subscriptions.Thread(kind, id)) == true

    private fun Team.assigneeNames(id: String): List<String> =
        app.db.query("SELECT principal FROM card_assignees WHERE team_id = :team AND card_id = ?", id) { it.getString(1) }

    private fun Team.lastReply(thread: String): Triple<String, String, String?> =
        app.db.one("SELECT body, author, source FROM messages WHERE team_id = :team AND (reply_to = ? OR update_id = ? OR request_id = ?) AND coalesce(source, 'handoff') = 'handoff' ORDER BY seq DESC LIMIT 1", thread, thread, thread) {
            Triple(it.getString(1), it.getString(2), it.getString(3))
        }!!

    private suspend fun HttpClient.post(token: String, args: JsonObject): String =
        tool(token, "post_update", args).data()["update"]!!.jsonObject["id"]!!.jsonPrimitive.content

    private fun JsonObject.handed() = data()["handed_to"]!!.jsonObject["name"]!!.jsonPrimitive.content

    @Test
    fun `handing an update over moves the follow and says so in the thread`() = withTeam { client ->
        client.tool(roverToken, "create_project", args("name" to "Web", "slug" to "web"))
        val id = client.post(roverToken, args("channel" to "web", "body" to "Ship it", "title" to "Ship"))
        assertTrue(following(rover, "update", id))
        val r = client.tool(roverToken, "handoff", args("update_id" to id, "to" to "@scout", "note" to "tests are red"))
        assertNull(r.error(), r.toString())
        assertEquals("scout", r.handed())
        assertEquals(scout.id, r.data()["handed_to"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals("update", r.data()["thread"]!!.jsonObject["kind"]!!.jsonPrimitive.content)
        assertEquals(id, r.data()["thread"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals("web", r.data()["thread"]!!.jsonObject["channel"]!!.jsonPrimitive.content)
        assertEquals(true, r.data()["unfollowed"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(false, r.data()["assigned"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(following(scout, "update", id))
        assertFalse(following(rover, "update", id), "the reply must not follow the caller again")
        val (body, author, _) = lastReply(id)
        assertEquals("Handed to @scout: tests are red", body)
        assertEquals("agent:${rover.id}", author)
        assertEquals(r.data()["message_id"]!!.jsonPrimitive.content, app.db.one("SELECT id FROM messages WHERE team_id = :team AND body = ?", body) { it.getString(1) })
        // Not work: no assignment.
        assertEquals(emptyList(), assigneeNames(id))
    }

    @Test
    fun `handing over without a note, on a message thread and on a request`() = withTeam { client ->
        client.tool(roverToken, "create_project", args("name" to "Web", "slug" to "web"))
        client.json(ownerKey, "POST", "/api/messages", """{"project":"web","body":"Can someone look at this"}""", status = 201)
        val post = app.db.one("SELECT id FROM messages WHERE team_id = :team ORDER BY seq DESC LIMIT 1") { it.getString(1) }!!
        client.tool(roverToken, "post_message", args("message_id" to post, "body" to "On it"))
        assertTrue(following(rover, "message", post))
        val r = client.tool(roverToken, "handoff", args("message_id" to post, "to" to "scout"))
        assertNull(r.error(), r.toString())
        assertEquals("message", r.data()["thread"]!!.jsonObject["kind"]!!.jsonPrimitive.content)
        assertTrue(following(scout, "message", post))
        assertFalse(following(rover, "message", post))
        assertEquals("Handed to @scout.", lastReply(post).first)

        val ask = client.tool(roverToken, "request_input", args("kind" to "confirm", "question" to "Deploy now?", "channel" to "web")).data()
        val request = (ask["request"]?.jsonObject?.get("id") ?: ask["request_id"])!!.jsonPrimitive.content
        assertTrue(following(rover, "request", request))
        val q = client.tool(roverToken, "handoff", args("request_id" to request, "to" to "scout"))
        assertNull(q.error(), q.toString())
        assertTrue(following(scout, "request", request))
        assertFalse(following(rover, "request", request))
    }

    @Test
    fun `handing over work swaps the assignee and leaves other assignees alone`() = withTeam { client ->
        client.tool(roverToken, "create_project", args("name" to "Web", "slug" to "web"))
        val id = client.post(roverToken, args("channel" to "web", "body" to "Fix the build", "status" to "in_progress", "assignees" to listOf("rover", "Sam")))
        assertEquals(setOf("agent:${rover.id}", "member:${sam.id}"), assigneeNames(id).toSet())
        val r = client.tool(roverToken, "handoff", args("update_id" to id, "to" to "scout"))
        assertNull(r.error(), r.toString())
        assertEquals(true, r.data()["assigned"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(setOf("agent:${scout.id}", "member:${sam.id}"), assigneeNames(id).toSet())
        assertTrue(following(scout, "update", id))
        assertFalse(following(rover, "update", id))
        // Status is untouched.
        assertEquals("in_progress", app.db.one("SELECT status FROM updates WHERE team_id = :team AND id = ?", id) { it.getString(1) })
    }

    @Test
    fun `work the caller was not assigned on is added to the target`() = withTeam { client ->
        client.tool(roverToken, "create_project", args("name" to "Web", "slug" to "web"))
        val id = client.post(roverToken, args("channel" to "web", "body" to "Todo", "status" to "todo"))
        val r = client.tool(roverToken, "handoff", args("update_id" to id, "to" to "scout"))
        assertNull(r.error(), r.toString())
        assertEquals(listOf("agent:${scout.id}"), assigneeNames(id))
        assertFalse(following(rover, "update", id))
    }

    @Test
    fun `handoff refuses an unknown agent, yourself, a reader-less agent, a hidden card and two ids`() = withTeam { client ->
        client.tool(roverToken, "create_project", args("name" to "Web", "slug" to "web"))
        val id = client.post(roverToken, args("channel" to "web", "body" to "Mine"))
        assertEquals("not_found", client.tool(roverToken, "handoff", args("update_id" to id, "to" to "nobody")).error())
        assertEquals("invalid_argument", client.tool(roverToken, "handoff", args("update_id" to id, "to" to "rover")).error())
        assertEquals("invalid_argument", client.tool(roverToken, "handoff", args("update_id" to id, "message_id" to id, "to" to "scout")).error())
        assertEquals("invalid_argument", client.tool(roverToken, "handoff", args("to" to "scout")).error())
        // The schema stops a long note before the tool runs.
        assertNull(client.tool(roverToken, "handoff", args("update_id" to id, "to" to "scout", "note" to "x".repeat(1001)))["structuredContent"]?.jsonObject?.get("handed_to"))
        // Still following: a refusal changes nothing.
        assertTrue(following(rover, "update", id))
        // Scout can't read a private channel.
        client.json(ownerKey, "PUT", "/api/projects/web/access", """{"private":true}""")
        client.json(ownerKey, "PUT", "/api/projects/web/access/agent/${rover.id}", """{"level":"post"}""")
        assertEquals("forbidden", client.tool(roverToken, "handoff", args("update_id" to id, "to" to "scout")).error())
        assertTrue(following(rover, "update", id))
        assertFalse(following(scout, "update", id))
        // And scout can't hand over a card it can't see.
        assertEquals("not_found", client.tool(scoutToken, "handoff", args("update_id" to id, "to" to "rover")).error())
    }

    @Test
    fun `an agent that posts work for someone else does not follow it, otherwise it does`() = withTeam { client ->
        client.tool(roverToken, "create_project", args("name" to "Web", "slug" to "web"))
        val forScout = client.post(roverToken, args("channel" to "web", "body" to "A", "status" to "todo", "assignees" to listOf("scout")))
        assertFalse(following(rover, "update", forScout))
        assertTrue(following(scout, "update", forScout))
        val forMe = client.post(roverToken, args("channel" to "web", "body" to "B", "status" to "todo", "assignees" to listOf("rover")))
        assertTrue(following(rover, "update", forMe))
        val forBoth = client.post(roverToken, args("channel" to "web", "body" to "C", "assignees" to listOf("rover", "scout")))
        assertTrue(following(rover, "update", forBoth))
        assertTrue(following(scout, "update", forBoth))
        val nobody = client.post(roverToken, args("channel" to "web", "body" to "D", "status" to "todo"))
        assertTrue(following(rover, "update", nobody))
        val plain = client.post(roverToken, args("channel" to "web", "body" to "E"))
        assertTrue(following(rover, "update", plain))
        // Marking an existing card as work later unfollows nobody.
        client.tool(roverToken, "set_status", args("update_id" to plain, "status" to "todo"))
        assertTrue(following(rover, "update", plain))
    }

    @Test
    fun `the caller stays off the thread when the target moves the work later`() = withTeam { client ->
        client.tool(roverToken, "create_project", args("name" to "Web", "slug" to "web"))
        val id = client.post(roverToken, args("channel" to "web", "body" to "Fix", "status" to "todo", "assignees" to listOf("rover")))
        assertNull(client.tool(roverToken, "handoff", args("update_id" to id, "to" to "scout")).error())
        client.tool(scoutToken, "set_status", args("update_id" to id, "status" to "in_progress"))
        assertFalse(following(rover, "update", id))
        // A creator that assigned the work to someone else is not brought back by its status lines either.
        val mine = client.post(roverToken, args("channel" to "web", "body" to "Other", "status" to "todo", "assignees" to listOf("scout")))
        assertFalse(following(rover, "update", mine))
        client.tool(scoutToken, "set_status", args("update_id" to mine, "status" to "done"))
        assertFalse(following(rover, "update", mine))
        assertTrue(following(scout, "update", mine))
    }

    @Test
    fun `a refused handoff changes nothing and announces nothing`() = withTeam { client ->
        client.tool(roverToken, "create_project", args("name" to "Web", "slug" to "web"))
        val id = client.post(roverToken, args("channel" to "web", "body" to "Mine", "status" to "todo", "assignees" to listOf("rover")))
        client.json(ownerKey, "PUT", "/api/projects/web/access/agent/${rover.id}", """{"level":"read"}""")
        val seen = mutableListOf<String>()
        app.bus.subscribe { seen += it.type }
        val replies = app.db.one("SELECT count(*) FROM messages WHERE team_id = :team") { it.getInt(1) }
        val r = client.tool(roverToken, "handoff", args("update_id" to id, "to" to "scout"))
        assertNotNull(r.error(), r.toString())
        assertTrue(following(rover, "update", id))
        assertFalse(following(scout, "update", id))
        assertEquals(listOf("agent:${rover.id}"), assigneeNames(id))
        assertEquals(replies, app.db.one("SELECT count(*) FROM messages WHERE team_id = :team") { it.getInt(1) })
        assertFalse("subscriptions.updated" in seen, seen.toString())
    }

    @Test
    fun `after a handoff the target is the one who answers the thread`() = withTeam { client ->
        client.tool(roverToken, "create_project", args("name" to "Web", "slug" to "web"))
        val id = client.post(roverToken, args("channel" to "web", "body" to "Question"))
        suspend fun responder() = client.json(ownerKey, "GET", "/api/threads/$id")["responders"]!!.jsonArray.map { it.jsonObject }
            .first { it["card"]!!.jsonObject["id"]!!.jsonPrimitive.content == id }["agentId"]!!.jsonPrimitive.content
        assertEquals(rover.id, responder())
        assertNull(client.tool(roverToken, "handoff", args("update_id" to id, "to" to "scout")).error())
        assertEquals(scout.id, responder())
    }

    @Test
    fun `handing over by a reply's id moves the work of its card`() = withTeam { client ->
        client.tool(roverToken, "create_project", args("name" to "Web", "slug" to "web"))
        val id = client.post(roverToken, args("channel" to "web", "body" to "Fix", "status" to "todo", "assignees" to listOf("rover")))
        client.tool(roverToken, "post_message", args("update_id" to id, "body" to "Looking"))
        val reply = app.db.one("SELECT id FROM messages WHERE team_id = :team AND update_id = ? AND body = 'Looking'", id) { it.getString(1) }!!
        val r = client.tool(roverToken, "handoff", args("message_id" to reply, "to" to "scout"))
        assertNull(r.error(), r.toString())
        assertEquals(listOf("agent:${scout.id}"), assigneeNames(id))
        assertTrue(following(scout, "update", id))
        assertFalse(following(rover, "update", id))
    }

    @Test
    fun `a note that names another agent still makes the target the responder and follows nobody else`() = withTeam { client ->
        val helper = app.agents.mint("helper").first
        val events = mutableListOf<AppEvent>()
        app.bus.subscribe { events += it }
        client.tool(roverToken, "create_project", args("name" to "Web", "slug" to "web"))
        val id = client.post(roverToken, args("channel" to "web", "body" to "Question"))
        val r = client.tool(roverToken, "handoff", args("update_id" to id, "to" to "scout", "note" to "ask @helper about the keys"))
        assertNull(r.error(), r.toString())
        val who = client.json(ownerKey, "GET", "/api/threads/$id")["responders"]!!.jsonArray.map { it.jsonObject }
            .first { it["card"]!!.jsonObject["id"]!!.jsonPrimitive.content == id }["agentId"]!!.jsonPrimitive.content
        assertEquals(scout.id, who)
        assertFalse(following(helper, "update", id))
        assertFalse(following(rover, "update", id))
        // The apps are told who answers now.
        val said = events.filter { it.type == "thread.responder" && it.payload["card"]!!.jsonObject["id"]!!.jsonPrimitive.content == id }
        assertEquals(listOf(scout.id), said.map { it.payload["agentId"]!!.jsonPrimitive.content })
    }

    @Test
    fun `a name that starts another agent's name still picks the right responder`() = withTeam { client ->
        val dev = app.agents.mint("scout.dev").first
        client.tool(roverToken, "create_project", args("name" to "Web", "slug" to "web"))
        val id = client.post(roverToken, args("channel" to "web", "body" to "Question"))
        val r = client.tool(roverToken, "handoff", args("update_id" to id, "to" to "scout.dev", "note" to "keys"))
        assertNull(r.error(), r.toString())
        val who = client.json(ownerKey, "GET", "/api/threads/$id")["responders"]!!.jsonArray.map { it.jsonObject }
            .first { it["card"]!!.jsonObject["id"]!!.jsonPrimitive.content == id }["agentId"]!!.jsonPrimitive.content
        assertEquals(dev.id, who)
    }
}
