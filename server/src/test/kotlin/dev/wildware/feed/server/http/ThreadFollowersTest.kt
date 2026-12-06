package dev.wildware.feed.server.http

import dev.wildware.feed.server.App
import dev.wildware.feed.server.Config
import dev.wildware.feed.server.auth.Passwords
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.domain.Agents
import dev.wildware.feed.server.domain.Messages
import dev.wildware.feed.server.domain.People
import dev.wildware.feed.server.events.AppEvent
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Who follows a thread (docs/THREAD_FOLLOWERS.md): the small lines when an agent starts or stops
 * following, who hears the thread, and the owner adding or removing an agent.
 */
class ThreadFollowersTest {
    private fun config(dir: String) = Config(
        dataDir = dir, adminPasswordHash = Passwords.hash("owner password"), sessionSecret = "s".repeat(32), tokenSecret = "t".repeat(32),
        publicBaseUrl = "http://127.0.0.1", maxImageBytes = 1_000_000, maxVideoBytes = 1_000_000, maxFileBytes = 1_000_000, holdSeconds = 1,
        apns = null, port = 0, host = "127.0.0.1", origin = "http://127.0.0.1",
    )

    private class Team(val app: App) {
        val ownerKey = app.devices.mint("Owner phone").second
        val rover: Agents.Agent
        val roverToken: String
        val scout: Agents.Agent
        val scoutToken: String
        val events = mutableListOf<AppEvent>()

        init {
            app.agents.mint("rover").let { (a, t) -> rover = a; roverToken = t }
            app.agents.mint("scout").let { (a, t) -> scout = a; scoutToken = t }
            app.bus.subscribe { events += it }
        }

        /** The thread's lines about following, oldest first. */
        fun lines(update: String): List<String> =
            app.db.query("SELECT body FROM messages WHERE team_id = :team AND update_id = ? AND source = ? ORDER BY seq", update, Messages.FOLLOW) { it.getString(1) }
    }

    private fun withTeam(block: suspend Team.(HttpClient) -> Unit) {
        val dir = Files.createTempDirectory("thread-followers").toFile()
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
        val result = Wire.json.parseToJsonElement(r.bodyAsText()).jsonObject["result"]!!.jsonObject
        assertTrue(result["isError"] == null, "$name failed: $result")
        return result["structuredContent"]!!.jsonObject
    }

    private fun args(vararg pairs: Pair<String, String>) = buildJsonObject { for ((k, v) in pairs) put(k, v) }

    /** Channel `web`; rover posts an update there and so follows it. Scout follows nothing. */
    private suspend fun Team.update(client: HttpClient): String {
        client.tool(roverToken, "create_project", args("name" to "Web", "slug" to "web"))
        return client.tool(roverToken, "post_update", args("channel" to "web", "body" to "Deploying the checkout fix"))["update"]!!.jsonObject["id"]!!.jsonPrimitive.content
    }

    private fun JsonObject.followers() = this["followers"]!!.jsonArray.map { it.jsonObject }
    private fun JsonObject.str(key: String) = this[key]!!.jsonPrimitive.content

    @Test
    fun `an agent's own subscribe and unsubscribe leave one line each and repeats leave none`() = withTeam { client ->
        val id = update(client)
        assertEquals(emptyList(), lines(id), "an author following its own thread is not news")

        client.tool(scoutToken, "subscribe", args("update_id" to id))
        client.tool(scoutToken, "subscribe", args("update_id" to id))
        assertEquals(listOf("scout followed this thread"), lines(id))

        client.tool(scoutToken, "unsubscribe", args("update_id" to id))
        client.tool(scoutToken, "unsubscribe", args("update_id" to id))
        assertEquals(listOf("scout followed this thread", "scout stopped following this thread"), lines(id))

        // Never news to the agents: no agent reads the lines as messages.
        assertTrue(app.work.unread(rover.id, 50).none { it.body.contains("followed") || it.body.contains("stopped following") })
    }

    @Test
    fun `a line is never unread, never a notification and never reaches an agent`() = withTeam { client ->
        val id = update(client)
        app.work.unread(rover.id, 50)
        client.tool(scoutToken, "subscribe", args("update_id" to id))
        client.json(ownerKey, "PUT", "/api/cards/update/$id/agents/${rover.id}", """{"follows":true}""")
        client.json(ownerKey, "PUT", "/api/cards/update/$id/agents/${scout.id}", """{"follows":false}""")
        val ids = app.db.query("SELECT id FROM messages WHERE team_id = :team AND source = ?", Messages.FOLLOW) { it.getString(1) }
        assertTrue(ids.isNotEmpty())
        for (line in ids) {
            assertNull(app.notifications.forMessage(line), "no bell for $line")
            assertNull(dev.wildware.feed.server.push.PushMessages(app).reply(line), "no push for $line")
        }
        for (agent in listOf(rover, scout)) {
            val heard = app.work.unread(agent.id, 50).map { it.body }
            assertTrue(heard.none { it.contains("followed") || it.contains("added") || it.contains("removed") || it.contains("stopped") }, "$heard")
        }
    }

    @Test
    fun `the owner adds and removes an agent, with a line naming the owner, and reach changes`() = withTeam { client ->
        val id = update(client)
        val before = client.json(ownerKey, "GET", "/api/cards/update/$id/agents")
        assertEquals(listOf("rover"), before.followers().map { it.str("name") })
        assertEquals(listOf("scout"), before["candidates"]!!.jsonArray.map { it.jsonObject.str("name") })

        val added = client.json(ownerKey, "PUT", "/api/cards/update/$id/agents/${scout.id}", """{"follows":true}""")
        assertEquals("thread", added["follower"]!!.jsonObject.str("via"))
        assertEquals(1, lines(id).size)
        assertTrue(lines(id).single().endsWith(" added scout"), lines(id).toString())
        // Again: nothing changes, no second line.
        client.json(ownerKey, "PUT", "/api/cards/update/$id/agents/${scout.id}", """{"follows":true}""")
        assertEquals(1, lines(id).size)

        app.work.unread(scout.id, 50)
        client.json(ownerKey, "POST", "/api/messages", """{"update":"$id","body":"anyone there?"}""", status = 201)
        assertEquals(listOf("anyone there?"), app.work.unread(scout.id, 50).map { it.body }, "scout hears the thread now")
        assertTrue(client.json(ownerKey, "GET", "/api/cards/update/$id/agents").followers().map { it.str("name") }.containsAll(listOf("rover", "scout")))

        val removed = client.json(ownerKey, "PUT", "/api/cards/update/$id/agents/${scout.id}", """{"follows":false}""")
        assertTrue(removed["follower"] is kotlinx.serialization.json.JsonNull)
        assertTrue(lines(id).last().endsWith(" removed scout"))
        client.json(ownerKey, "PUT", "/api/cards/update/$id/agents/${scout.id}", """{"follows":false}""", status = 200)
        assertEquals(2, lines(id).size)
        app.work.unread(scout.id, 50)
        client.json(ownerKey, "POST", "/api/messages", """{"update":"$id","body":"scout gone?"}""", status = 201)
        assertEquals(emptyList(), app.work.unread(scout.id, 50).map { it.body })

        // The app's open thread is told to read the list again.
        assertTrue(events.any { it.type == "thread.followers" })
    }

    @Test
    fun `an agent that hears the channel is listed by channel and cannot be taken off the thread alone`() = withTeam { client ->
        val id = update(client)
        client.tool(scoutToken, "subscribe", args("channel" to "web"))
        val list = client.json(ownerKey, "GET", "/api/cards/update/$id/agents").followers()
        assertEquals(listOf("thread" to "rover", "channel" to "scout"), list.map { it.str("via") to it.str("name") })
        assertEquals(false, list.last()["canRemove"]!!.jsonPrimitive.content.toBoolean())
        client.json(ownerKey, "PUT", "/api/cards/update/$id/agents/${scout.id}", """{"follows":false}""", status = 409)
        assertEquals(emptyList(), lines(id))

        // Taking the one that follows the thread itself off leaves it hearing the channel.
        client.json(ownerKey, "PUT", "/api/cards/update/$id/agents/${rover.id}", """{"follows":false}""")
        assertEquals(1, lines(id).size)
    }

    @Test
    fun `an agent cannot use the owner routes and bad input is refused`() = withTeam { client ->
        val id = update(client)
        val asAgent = client.call(scoutToken, "PUT", "/api/cards/update/$id/agents/${scout.id}", """{"follows":true}""")
        assertTrue(asAgent.status.value in setOf(401, 403), "${asAgent.status}")
        assertTrue(client.call(scoutToken, "GET", "/api/cards/update/$id/agents").status.value in setOf(401, 403))
        client.json(ownerKey, "PUT", "/api/cards/update/$id/agents/${scout.id}", """{"follows":"yes"}""", status = 400)
        client.json(ownerKey, "PUT", "/api/cards/update/$id/agents/nobody", """{"follows":true}""", status = 404)
        client.json(ownerKey, "PUT", "/api/cards/update/nothing/agents/${scout.id}", """{"follows":true}""", status = 404)
        assertEquals(emptyList(), lines(id))
    }

    @Test
    fun `an @mention that makes an agent follow leaves a line, once`() = withTeam { client ->
        val id = update(client)
        client.json(ownerKey, "POST", "/api/messages", """{"update":"$id","body":"@scout can you look?"}""", status = 201)
        assertEquals(listOf("scout followed this thread"), lines(id))
        client.json(ownerKey, "POST", "/api/messages", """{"update":"$id","body":"@scout again"}""", status = 201)
        assertEquals(1, lines(id).size)
    }

    @Test
    fun `calls at once from one agent leave one line each, in order`() = withTeam { client ->
        val id = update(client)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            kotlinx.coroutines.coroutineScope { (1..8).map { async { client.tool(scoutToken, "subscribe", args("update_id" to id)) } }.forEach { it.await() } }
        }
        assertEquals(listOf("scout followed this thread"), lines(id))
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            kotlinx.coroutines.coroutineScope { (1..8).map { async { client.tool(scoutToken, "unsubscribe", args("update_id" to id)) } }.forEach { it.await() } }
        }
        assertEquals(listOf("scout followed this thread", "scout stopped following this thread"), lines(id))
    }

    @Test
    fun `an agent that can only read still leaves its follow line`() = withTeam { client ->
        val id = update(client)
        client.json(ownerKey, "PUT", "/api/projects/web/access/agent/${scout.id}", """{"level":"read"}""")
        client.tool(scoutToken, "subscribe", args("update_id" to id))
        client.tool(scoutToken, "unsubscribe", args("update_id" to id))
        assertEquals(listOf("scout followed this thread", "scout stopped following this thread"), lines(id))
    }

    @Test
    fun `adding an agent that already hears the channel changes nothing`() = withTeam { client ->
        val id = update(client)
        client.tool(scoutToken, "subscribe", args("channel" to "web"))
        val answer = client.json(ownerKey, "PUT", "/api/cards/update/$id/agents/${scout.id}", """{"follows":true}""")
        assertEquals("channel", answer["follower"]!!.jsonObject.str("via"))
        assertEquals(emptyList(), lines(id))
        val rows = app.db.query("SELECT count(*) FROM thread_subscriptions WHERE team_id = :team AND subscriber = ? AND thread_id = ?", "agent:${scout.id}", id) { it.getInt(1) }.single()
        assertEquals(0, rows)
    }
}
