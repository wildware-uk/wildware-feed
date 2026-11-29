package dev.wildware.feed.server.http

import dev.wildware.feed.server.App
import dev.wildware.feed.server.Config
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.domain.Agents
import dev.wildware.feed.server.domain.feed
import dev.wildware.feed.server.events.AppEvent
import dev.wildware.feed.server.push.Apns
import dev.wildware.feed.server.push.ApnsResponse
import dev.wildware.feed.server.push.PushMessage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Live statuses on threads (migration 084, docs/THREAD_STATUS.md): the tool, the owner's routes, the event and the alert. */
class ThreadStatusTest {
    private val config = Config(
        dataDir = "unused", adminPasswordHash = "\$argon2id\$x", sessionSecret = "s".repeat(32), tokenSecret = "t".repeat(32),
        publicBaseUrl = "https://dashboard.example.com", maxImageBytes = 1, maxVideoBytes = 1, maxFileBytes = 1, holdSeconds = 1,
        apns = null, port = 0, host = "127.0.0.1", origin = "http://127.0.0.1",
    )

    private class Ctx(val app: App, val base: String, val key: String, val alpha: Agents.Agent, val beta: Agents.Agent, val events: List<AppEvent>)

    private var now = 1_700_000_000_000L

    private fun withServer(block: Ctx.() -> Unit) {
        val app = App(config, Database.memory(), clock = { now })
        app.feed.projects.create("Web", null, null)
        val (_, key) = app.devices.mint("Phone")
        val (alpha, _) = app.agents.mint("Rover")
        val (beta, _) = app.agents.mint("Scout")
        val events = CopyOnWriteArrayList<AppEvent>()
        app.bus.subscribe { if (it.type == "thread_status.updated") events += it }
        val server = FeedServer(app).start()
        try {
            Ctx(app, "http://127.0.0.1:${server.port}", key, alpha, beta, events).block()
        } finally {
            server.stop()
            app.close()
        }
    }

    private fun j(text: String): JsonElement = Wire.json.parseToJsonElement(text)

    private fun Ctx.tool(name: String, args: String, by: Agents.Agent = alpha): JsonObject = runBlocking {
        app.tools.call(app, by, buildJsonObject { put("name", name); put("arguments", j(args)) }).json
    }

    private fun Ctx.ok(name: String, args: String, by: Agents.Agent = alpha): JsonObject {
        val result = tool(name, args, by)
        assertTrue(result["isError"] == null, "$name failed: $result")
        return result["structuredContent"]!!.jsonObject
    }

    private fun Ctx.refused(name: String, args: String, by: Agents.Agent = alpha): String {
        val result = tool(name, args, by)
        assertTrue(result["isError"] != null, "$name was not refused: $result")
        // A tool's own refusal says its code; the schema check's says it in words.
        return result["structuredContent"]?.jsonObject?.s("error") ?: if ("invalid" in result.toString().lowercase()) "invalid_argument" else result.toString()
    }

    private val http = HttpClient.newHttpClient()

    private fun Ctx.owner(method: String, path: String): Pair<Int, JsonObject> {
        val request = HttpRequest.newBuilder(URI.create("$base$path")).header("Authorization", "Bearer $key")
            .method(method, HttpRequest.BodyPublishers.noBody()).build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return response.statusCode() to Wire.json.parseToJsonElement(response.body()).jsonObject
    }

    private fun JsonObject.s(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
    private fun JsonObject.o(key: String) = this[key]!!.jsonObject

    private fun Ctx.update(): String = ok("post_update", """{"channel":"web","body":"Deploy"}""").o("update").s("id")!!

    private fun Ctx.rows(): Long = app.db.one("SELECT count(*) FROM thread_statuses WHERE team_id = :team") { it.getLong(1) }!!

    @Test
    fun `an agent creates its status, and setting it again replaces it`() = withServer {
        val updateId = update()
        val made = ok("set_thread_status", """{"update_id":"$updateId","text":"Running the migration"}""")
        assertEquals("working", made.o("status").s("state"))
        assertEquals("Running the migration", made.o("status").s("text"))
        assertEquals("Rover", made.o("status").s("agent_name"))
        assertEquals(updateId, made.o("thread").s("id"))

        now += 60_000
        val replaced = ok("set_thread_status", """{"update_id":"$updateId","text":"Waiting on the Heroku key","state":"blocked"}""")
        assertEquals("blocked", replaced.o("status").s("state"))
        assertEquals(1L, rows())
        // State left out keeps the one it had.
        val kept = ok("set_thread_status", """{"update_id":"$updateId","text":"Still waiting on the key"}""")
        assertEquals("blocked", kept.o("status").s("state"))
        // Nothing was posted in the thread.
        assertEquals(0L, app.db.one("SELECT count(*) FROM messages WHERE team_id = :team") { it.getLong(1) })

        // get_messages on the thread returns it.
        val thread = ok("get_messages", """{"update_id":"$updateId"}""").o("thread")
        val statuses = thread["statuses"]!!.jsonArray
        assertEquals(1, statuses.size)
        assertEquals("Still waiting on the key", statuses[0].jsonObject.s("text"))
    }

    @Test
    fun `one status per agent per thread, whichever message names it`() = withServer {
        val updateId = update()
        val replyId = ok("post_message", """{"update_id":"$updateId","body":"On it"}""").o("message").s("id")!!
        ok("set_thread_status", """{"update_id":"$updateId","text":"One"}""")
        // A reply in the thread names the same thread, so this replaces it.
        val again = ok("set_thread_status", """{"message_id":"$replyId","text":"Two"}""")
        assertEquals(updateId, again.o("thread").s("id"))
        assertEquals("update", again.o("thread").s("kind"))
        assertEquals(1L, rows())
        // Another agent keeps its own.
        ok("set_thread_status", """{"update_id":"$updateId","text":"Reviewing","state":"working"}""", by = beta)
        assertEquals(2L, rows())
        val (status, body) = owner("GET", "/api/thread-statuses")
        assertEquals(200, status)
        val list = body["statuses"]!!.jsonArray.map { it.jsonObject }
        assertEquals(setOf("Two", "Reviewing"), list.map { it.s("text") }.toSet())
        assertEquals(setOf("Rover", "Scout"), list.map { it.s("agentName") }.toSet())
        assertTrue(body.s("seq") != null)
    }

    @Test
    fun `an agent clears its status with clear, or null text`() = withServer {
        val updateId = update()
        ok("set_thread_status", """{"update_id":"$updateId","text":"Working"}""")
        val cleared = ok("set_thread_status", """{"update_id":"$updateId","clear":true}""")
        assertEquals("true", cleared.s("cleared"))
        assertEquals(0L, rows())
        ok("set_thread_status", """{"update_id":"$updateId","text":"Back"}""")
        ok("set_thread_status", """{"update_id":"$updateId","text":null}""")
        assertEquals(0L, rows())
        // Clearing what isn't there is a quiet success.
        ok("set_thread_status", """{"update_id":"$updateId","clear":true}""")
    }

    @Test
    fun `the owner clears an agent's status`() = withServer {
        val updateId = update()
        ok("set_thread_status", """{"update_id":"$updateId","text":"Working"}""")
        val (status, body) = owner("DELETE", "/api/cards/update/$updateId/statuses/${alpha.id}")
        assertEquals(200, status)
        assertEquals("true", body.s("cleared"))
        assertEquals(0L, rows())
        assertEquals("clear", events.last().payload.s("action"))
        assertEquals("false", owner("DELETE", "/api/cards/update/$updateId/statuses/${alpha.id}").second.s("cleared"))
    }

    @Test
    fun `bad text, a bad state, no thread or two are refused`() = withServer {
        val updateId = update()
        assertEquals("invalid_argument", refused("set_thread_status", """{"update_id":"$updateId","text":"${"x".repeat(281)}"}"""))
        assertEquals("invalid_argument", refused("set_thread_status", """{"update_id":"$updateId","text":"x","state":"sleeping"}"""))
        assertEquals("invalid_argument", refused("set_thread_status", """{"text":"x"}"""))
        assertEquals("invalid_argument", refused("set_thread_status", """{"update_id":"$updateId","message_id":"M","text":"x"}"""))
        assertEquals("invalid_argument", refused("set_thread_status", """{"update_id":"$updateId"}"""))
        // 280 characters is fine, counted as characters, not bytes.
        ok("set_thread_status", """{"update_id":"$updateId","text":"${"é".repeat(280)}"}""")
        assertEquals(1L, rows())
    }

    @Test
    fun `a missing thread or another team's is not found`() = withServer {
        assertEquals("not_found", refused("set_thread_status", """{"update_id":"01NOPE","text":"x"}"""))
        val updateId = update()
        app.db.update("INSERT INTO teams (id, slug, name, created_at) VALUES ('other', 'other', 'Other', 1)")
        dev.wildware.feed.server.db.Tenant.with("other") {
            val (stranger, _) = app.agents.mint("stranger")
            assertEquals("not_found", refused("set_thread_status", """{"update_id":"$updateId","text":"x"}""", by = stranger))
            assertTrue(app.feed.statuses.visible().isEmpty())
        }
        ok("set_thread_status", """{"update_id":"$updateId","text":"Mine"}""")
        dev.wildware.feed.server.db.Tenant.with("other") { assertTrue(app.feed.statuses.visible().isEmpty()) }
        assertEquals(1, app.feed.statuses.visible().size)
    }

    @Test
    fun `every change publishes a live event, and only blocked or waiting alerts`() = withServer {
        val updateId = update()
        ok("set_thread_status", """{"update_id":"$updateId","text":"Starting"}""")
        ok("set_thread_status", """{"update_id":"$updateId","text":"Key refused","state":"blocked"}""")
        ok("set_thread_status", """{"update_id":"$updateId","text":"Key still refused"}""")
        ok("set_thread_status", """{"update_id":"$updateId","text":"Which region?","state":"waiting"}""")
        ok("set_thread_status", """{"update_id":"$updateId","text":"Deployed","state":"done"}""")
        ok("set_thread_status", """{"update_id":"$updateId","clear":true}""")
        assertEquals(6, events.size)
        val first = events.first().payload
        assertEquals(updateId, first.o("card").s("id"))
        assertEquals("update", first.o("card").s("kind"))
        assertEquals(alpha.id, first.s("agentId"))
        assertTrue(first.s("projectId") != null)
        // Ids, not words: the text never rides on the event.
        assertTrue(events.none { "refused" in it.payload.toString() })
        assertEquals(listOf("false", "true", "false", "true", "false", "false"), events.map { it.payload.s("alert") })
        assertEquals(listOf("set", "set", "set", "set", "set", "clear"), events.map { it.payload.s("action") })
    }

    @Test
    fun `a status moving into blocked alerts the phone with its words`() = withServer {
        val updateId = update()
        ok("set_thread_status", """{"update_id":"$updateId","text":"**Waiting** on the Heroku key","state":"blocked"}""")
        val apns = Apns(app, Config.Apns("KEY123", "TEAM456", "/unused.p8", "dev.example.feed")) { ApnsResponse(200, null) }
        val alert = apns.alertFor(events.last())!!
        assertEquals(
            PushMessage("Rover is blocked", "Waiting on the Heroku key", "https://dashboard.example.com/projects/web?focus=$updateId", "status-update-$updateId-${alpha.id}"),
            alert.message,
        )
        ok("set_thread_status", """{"update_id":"$updateId","text":"Which region?","state":"waiting"}""")
        assertEquals("Rover is waiting on you", apns.alertFor(events.last())!!.message.title)
        ok("set_thread_status", """{"update_id":"$updateId","text":"Deploying","state":"working"}""")
        assertNull(apns.alertFor(events.last()))
    }

    @Test
    fun `deleting the card takes its statuses with it`() = withServer {
        val updateId = update()
        ok("set_thread_status", """{"update_id":"$updateId","text":"Working"}""")
        ok("delete_update", """{"update_id":"$updateId"}""")
        assertEquals(0L, rows())
    }
}
