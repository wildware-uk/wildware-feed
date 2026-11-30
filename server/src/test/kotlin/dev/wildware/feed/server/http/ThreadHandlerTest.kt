package dev.wildware.feed.server.http

import dev.wildware.feed.server.App
import dev.wildware.feed.server.Config
import dev.wildware.feed.server.auth.Passwords
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.domain.Agents
import dev.wildware.feed.server.domain.People
import dev.wildware.feed.server.domain.ResponderEvents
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
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Who handles each thread, as the apps see it (docs/THREAD_RESPONDER.md "The app"): the `responders`
 * on card and thread reads, handing a thread over by assigning an agent, who may do that, and the
 * `thread.responder` event that tells open apps it changed.
 */
class ThreadHandlerTest {
    private fun config(dir: String) = Config(
        dataDir = dir, adminPasswordHash = Passwords.hash("owner password"), sessionSecret = "s".repeat(32), tokenSecret = "t".repeat(32),
        publicBaseUrl = "http://127.0.0.1", maxImageBytes = 1_000_000, maxVideoBytes = 1_000_000, maxFileBytes = 1_000_000, holdSeconds = 1,
        apns = null, port = 0, host = "127.0.0.1", origin = "http://127.0.0.1",
    )

    private class Team(val app: App) {
        val ownerKey = app.devices.mint("Owner phone").second
        val sam: People.Person
        val samKey: String
        val rover: Agents.Agent
        val roverToken: String
        val scout: Agents.Agent
        val scoutToken: String
        val events = mutableListOf<AppEvent>()

        init {
            val (_, invite) = app.people.invite(app.people.find(People.FOUNDER)!!, People.Role.MEMBER, "sam@example.test")
            sam = app.people.accept(invite, "Sam", "sam@example.test", "password for Sam")
            samKey = app.devices.mint("Sam phone", sam.id).second
            app.agents.mint("rover").let { (a, t) -> rover = a; roverToken = t }
            app.agents.mint("scout").let { (a, t) -> scout = a; scoutToken = t }
            app.bus.subscribe { events += it }
        }

        /** The agent each `thread.responder` event named, in order, for [card]. */
        fun handedTo(card: String): List<String?> = events.filter { it.type == ResponderEvents.EVENT && it.payload["card"]!!.jsonObject.s("id") == card }
            .map { it.payload.s("agentId") }
    }

    private fun withTeam(block: suspend Team.(HttpClient) -> Unit) {
        val dir = Files.createTempDirectory("thread-handler").toFile()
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

    /** The `responders` entry for card [id] in a read. */
    private fun JsonObject.responderOf(id: String): JsonObject =
        assertNotNull(this["responders"]!!.jsonArray.map { it.jsonObject }.firstOrNull { it["card"]!!.jsonObject.s("id") == id }, "no responder for $id in $this")

    private fun JsonObject.others(): List<String> = this["others"]!!.jsonArray.map { it.jsonObject.s("agentName")!! }

    /** Channel `web` that both agents follow, and an update rover posted there. */
    private suspend fun Team.update(client: HttpClient): String {
        client.tool(roverToken, "create_project", args("name" to "Web", "slug" to "web"))
        client.tool(scoutToken, "subscribe", args("channel" to "web"))
        return client.tool(roverToken, "post_update", args("channel" to "web", "body" to "Deploying the checkout fix"))["update"]!!.jsonObject.s("id")!!
    }

    @Test
    fun `card and thread reads say who handles each thread and who else is there`() = withTeam { client ->
        val updateId = update(client)
        client.tool(scoutToken, "post_message", args("update_id" to updateId, "body" to "I can check the tests"))
        client.json(ownerKey, "POST", "/api/messages", """{"project":"web","body":"Anyone free?"}""", status = 201)
        val post = app.db.one("SELECT id FROM messages WHERE team_id = :team AND body = ?", "Anyone free?") { it.getString(1) }!!

        val snapshot = client.json(ownerKey, "GET", "/api/snapshot")
        // Last in the read (before a team's people), so the parity suite can take it out.
        assertEquals("responders", snapshot.keys.last { it != "people" })
        val onUpdate = snapshot.responderOf(updateId)
        assertEquals(rover.id, onUpdate.s("agentId"))
        assertEquals("rover", onUpdate.s("agentName"))
        assertEquals(listOf("scout"), onUpdate.others())
        // A person's post nobody has taken yet: no agent handles it.
        assertEquals(JsonNull, snapshot.responderOf(post)["agentId"])

        // The thread's own read, the card on its own, and an older page of updates say the same.
        for (read in listOf(
            client.json(ownerKey, "GET", "/api/messages?update=$updateId"),
            client.json(ownerKey, "GET", "/api/threads/$updateId"),
            client.json(ownerKey, "GET", "/api/snapshot/updates"),
        )) {
            assertEquals("responders", read.keys.last())
            assertEquals(rover.id, read.responderOf(updateId).s("agentId"))
        }
    }

    @Test
    fun `assigning an agent hands the thread over and a later mention still wins`() = withTeam { client ->
        val updateId = update(client)
        // A person names scout alone: scout handles it from then on.
        client.json(ownerKey, "POST", "/api/messages", """{"update":"$updateId","body":"@scout can you take this?"}""", status = 201)
        assertEquals(listOf<String?>(scout.id), handedTo(updateId))

        // Handing it back by assigning rover beats that earlier mention.
        client.json(ownerKey, "POST", "/api/cards/update/$updateId/assignees", """{"assignees":["rover"],"mode":"set"}""")
        assertEquals(rover.id, client.json(ownerKey, "GET", "/api/messages?update=$updateId").responderOf(updateId).s("agentId"))
        assertEquals(listOf<String?>(scout.id, rover.id), handedTo(updateId))

        // Handing over again swaps the agent: "assigned scout; unassigned rover" names two, yet still hands over.
        client.json(ownerKey, "POST", "/api/cards/update/$updateId/assignees", """{"assignees":["scout"],"mode":"set"}""")
        assertEquals(scout.id, client.json(ownerKey, "GET", "/api/messages?update=$updateId").responderOf(updateId).s("agentId"))

        // A person naming one agent afterwards still wins, as designed.
        client.json(ownerKey, "POST", "/api/messages", """{"update":"$updateId","body":"@rover actually, you finish it"}""", status = 201)
        assertEquals(rover.id, client.json(ownerKey, "GET", "/api/messages?update=$updateId").responderOf(updateId).s("agentId"))
        assertEquals(listOf<String?>(scout.id, rover.id, scout.id, rover.id), handedTo(updateId))

        // Unassigning the agent an assignment handed it to undoes that hand-over, not the later mention.
        client.json(ownerKey, "POST", "/api/cards/update/$updateId/assignees", """{"assignees":[],"mode":"set"}""")
        assertEquals(rover.id, client.json(ownerKey, "GET", "/api/messages?update=$updateId").responderOf(updateId).s("agentId"))
    }

    @Test
    fun `only someone who may post in the channel can hand a thread over`() = withTeam { client ->
        val updateId = update(client)
        client.json(ownerKey, "PUT", "/api/projects/web/access/member/${sam.id}", """{"level":"read"}""")
        val refused = client.call(samKey, "POST", "/api/cards/update/$updateId/assignees", """{"assignees":["scout"],"mode":"set"}""")
        assertEquals(403, refused.status.value, refused.bodyAsText())
        assertEquals(rover.id, client.json(samKey, "GET", "/api/messages?update=$updateId").responderOf(updateId).s("agentId"))
        assertEquals(emptyList(), handedTo(updateId))

        client.json(ownerKey, "PUT", "/api/projects/web/access/member/${sam.id}", """{"level":"post"}""")
        client.json(samKey, "POST", "/api/cards/update/$updateId/assignees", """{"assignees":["scout"],"mode":"set"}""")
        assertEquals(listOf<String?>(scout.id), handedTo(updateId))
    }

    @Test
    fun `a claim or a first reply on an open post is announced and later lines are quiet`() = withTeam { client ->
        update(client)
        client.json(ownerKey, "POST", "/api/messages", """{"project":"web","body":"Who can look at the logs?"}""", status = 201)
        val post = app.db.one("SELECT id FROM messages WHERE team_id = :team AND body = ?", "Who can look at the logs?") { it.getString(1) }!!
        assertEquals(emptyList(), handedTo(post))

        // Scout claims it first: scout handles it.
        client.tool(scoutToken, "acknowledge", args("message_id" to post, "state" to "thinking"))
        assertEquals(listOf<String?>(scout.id), handedTo(post))
        // Rover's claim after changes nothing, and says nothing.
        client.tool(roverToken, "acknowledge", args("message_id" to post, "state" to "thinking"))
        assertEquals(listOf<String?>(scout.id), handedTo(post))

        // Rover replies first, though: a first reply beats a claim.
        client.tool(roverToken, "post_message", args("message_id" to post, "body" to "On it"))
        assertEquals(listOf<String?>(scout.id, rover.id), handedTo(post))
        // More lines from either change nothing, and say nothing.
        client.tool(scoutToken, "post_message", args("message_id" to post, "body" to "Me too"))
        client.tool(roverToken, "post_message", args("message_id" to post, "body" to "Found it"))
        assertEquals(listOf<String?>(scout.id, rover.id), handedTo(post))

        val event = app.bus.let { _ -> events.last { it.type == ResponderEvents.EVENT } }.payload
        assertEquals(JsonPrimitive("message"), event["card"]!!.jsonObject["kind"])
        assertEquals(scout.id, event.s("previousAgentId"))
        assertNotNull(event["projectId"])
        assertTrue(event.keys.containsAll(listOf("card", "projectId", "agentId", "previousAgentId")), event.toString())
        assertTrue(event.values.none { it is JsonArray })
    }
}

private fun JsonObject.s(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
