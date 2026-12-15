package dev.wildware.feed.server.http

import dev.wildware.feed.server.App
import dev.wildware.feed.server.Config
import dev.wildware.feed.server.db.Database
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Teammates (migration 091): a lead brings in helpers that talk under their own names and hear only their own threads. */
class TeammatesTest {
    private val config = Config(
        dataDir = "unused", adminPasswordHash = "\$argon2id\$x", sessionSecret = "s".repeat(32), tokenSecret = "t".repeat(32),
        publicBaseUrl = "https://dashboard.example.com", maxImageBytes = 1, maxVideoBytes = 1, maxFileBytes = 1, holdSeconds = 1,
        apns = null, port = 0, host = "127.0.0.1", origin = "https://dashboard.example.com",
    )

    private var now = 1_800_000_000_000L

    private fun withApp(block: suspend ApplicationTestBuilder.(App, String) -> Unit) {
        val app = App(config, Database.memory()) { now }
        val (_, key) = app.devices.mint("Phone")
        testApplication {
            application { feed(app) }
            block(app, key)
        }
        app.close()
    }

    /** A tools/call: the HTTP status, and the result (or the JSON-RPC error) as JSON. */
    private suspend fun ApplicationTestBuilder.call(token: String, tool: String, args: JsonObject = JsonObject(emptyMap())): Pair<Int, JsonObject> {
        val body = buildJsonObject {
            put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
            put("params", buildJsonObject { put("name", tool); put("arguments", args) })
        }
        val r: HttpResponse = client.post("/mcp") {
            header("Authorization", "Bearer $token")
            header("Accept", "application/json, text/event-stream")
            header("Content-Type", "application/json")
            setBody(body.toString())
        }
        val text = r.bodyAsText()
        val json = Wire.json.parseToJsonElement(text.lines().firstOrNull { it.startsWith("data: ") }?.removePrefix("data: ") ?: text).jsonObject
        return r.status.value to json
    }

    private fun JsonObject.data(): JsonObject = this["result"]!!.jsonObject["structuredContent"]!!.jsonObject
    private fun JsonObject.isError(): Boolean = this["result"]?.jsonObject?.get("isError")?.jsonPrimitive?.content == "true"
    private fun JsonObject.errorCode(): String? = this["result"]?.jsonObject?.get("structuredContent")?.jsonObject?.get("error")?.jsonPrimitive?.content

    private suspend fun ApplicationTestBuilder.claim(code: String): HttpResponse = client.post("/api/agent/teammates/claim") {
        header("Content-Type", "application/json")
        setBody(buildJsonObject { put("code", code) }.toString())
    }

    /** Register [name] for [leadToken] and claim it: the teammate's token. */
    private suspend fun ApplicationTestBuilder.teammate(leadToken: String, name: String, extra: JsonObject.() -> JsonObject = { this }): String {
        val (_, reg) = call(leadToken, "register_teammate", JsonObject(buildJsonObject { put("name", name) }.extra()))
        assertFalse(reg.isError(), "$reg")
        val code = reg.data()["claim_code"]!!.jsonPrimitive.content
        val claimed = claim(code)
        assertEquals(200, claimed.status.value)
        assertEquals("no-store", claimed.headers["Cache-Control"])
        return Wire.json.parseToJsonElement(claimed.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content
    }

    private fun messageBodies(result: JsonObject): List<String> =
        (result.data()["messages"] as? JsonArray ?: JsonArray(emptyList())).map { it.jsonObject["body"]?.jsonPrimitive?.content.orEmpty() }

    @Test
    fun `a claim code gives the teammate its own token once, and the lead never sees it`() = withApp { app, _ ->
        val (lead, leadToken) = app.agents.mint("astra")
        val (_, reg) = call(leadToken, "register_teammate", buildJsonObject { put("name", "astra-tests"); put("about", "Runs the tests") })
        val data = reg.data()
        val code = data["claim_code"]!!.jsonPrimitive.content
        assertFalse("token" in data, "registering never returns a token")

        // Before it is claimed nothing signs in as the teammate.
        val mate = app.teammates.live(lead.id).single()
        assertTrue(mate.claimPending)

        val first = claim(code)
        assertEquals(200, first.status.value)
        val body = Wire.json.parseToJsonElement(first.bodyAsText()).jsonObject
        val token = body["token"]!!.jsonPrimitive.content
        assertEquals("astra", body["lead"]!!.jsonPrimitive.content)
        assertEquals(404, claim(code).status.value, "a claim code works once")
        assertEquals(404, claim("not-a-code").status.value)

        val (status, me) = call(token, "list_members")
        assertEquals(200, status)
        val mine = me.data()["members"]!!.jsonArray.map { it.jsonObject }.single { it["name"]!!.jsonPrimitive.content == "astra-tests" }
        assertEquals("astra", mine["teammate_of"]!!.jsonPrimitive.content)
        assertEquals("true", mine["you"]!!.jsonPrimitive.content)
        // The token is stored only as a hash, like every agent token.
        val stored = app.db.one("SELECT token_hash FROM agents WHERE id = ?", mate.agent.id) { it.getString(1) }
        assertNotEquals(token, stored)
    }

    @Test
    fun `a stale claim code is refused and a teammate can't use the lead's tools`() = withApp { app, _ ->
        val (_, leadToken) = app.agents.mint("astra")
        val (_, reg) = call(leadToken, "register_teammate", buildJsonObject { put("name", "late") })
        val code = reg.data()["claim_code"]!!.jsonPrimitive.content
        now += 11 * 60_000L
        assertEquals(404, claim(code).status.value, "a claim code lasts 10 minutes")

        val token = teammate(leadToken, "helper")
        for (tool in listOf("register_teammate", "list_teammates", "start_pairing", "create_project", "share_secret", "request_secret_access")) {
            val args = when (tool) {
                "register_teammate", "start_pairing" -> buildJsonObject { put("name", "more") }
                "create_project" -> buildJsonObject { put("name", "x") }
                "share_secret" -> buildJsonObject { put("name", "x"); put("agent", "astra") }
                "request_secret_access" -> buildJsonObject { put("name", "x"); put("reason", "y") }
                else -> JsonObject(emptyMap())
            }
            val (_, r) = call(token, tool, args)
            assertEquals("not_for_teammates", r.errorCode(), "$tool: $r")
        }
        val (_, sub) = call(token, "subscribe", buildJsonObject { put("channel", "general") })
        assertTrue(sub.isError(), "a teammate can't follow a whole channel: $sub")
    }

    @Test
    fun `a released teammate's posts still carry its name in what the apps load`() = withApp { app, key ->
        val (_, leadToken) = app.agents.mint("astra")
        val mate = teammate(leadToken, "mate-names")
        assertFalse(call(leadToken, "create_project", buildJsonObject { put("name", "work") }).second.isError())
        val posted = call(mate, "post_update", buildJsonObject { put("channel", "work"); put("title", "From the helper"); put("body", "hello") })
        assertFalse(posted.second.isError(), "$posted")
        suspend fun loaded(path: String, field: String): JsonObject =
            Wire.json.parseToJsonElement(client.get(path) { header("Authorization", "Bearer $key") }.bodyAsText()).jsonObject[field]!!.jsonObject
        val author = app.db.one("SELECT agent_id FROM updates LIMIT 1") { it.getString(1) }!!
        assertEquals("mate-names", loaded("/api/snapshot", "agentNames")[author]!!.jsonPrimitive.content)
        assertFalse(call(leadToken, "release_teammate", buildJsonObject { put("name", "mate-names") }).second.isError())
        assertEquals("mate-names", loaded("/api/snapshot", "agentNames")[author]!!.jsonPrimitive.content)
    }

    @Test
    fun `release and idle expiry end the token, and removing the lead ends its teammates`() = withApp { app, key ->
        val (lead, leadToken) = app.agents.mint("astra")
        val a = teammate(leadToken, "mate-a")
        val b = teammate(leadToken, "mate-b")
        val c = teammate(leadToken, "mate-c", { JsonObject(this + ("idle_minutes" to JsonPrimitive(5))) })
        assertEquals(setOf("mate-a", "mate-b", "mate-c"), call(leadToken, "list_teammates").second.data()["teammates"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet())

        // Released by its lead: the token stops at once.
        assertFalse(call(leadToken, "release_teammate", buildJsonObject { put("name", "mate-a") }).second.isError())
        assertEquals(401, call(a, "list_members").first)
        // Another lead can't release it.
        val (_, otherToken) = app.agents.mint("claude")
        assertEquals("not_found", call(otherToken, "release_teammate", buildJsonObject { put("name", "mate-b") }).second.errorCode())

        // Idle past its limit: refused at sign-in, and the sweep takes it off the lists.
        now += 6 * 60_000L
        assertEquals(401, call(c, "list_members").first)
        assertEquals(200, call(b, "list_members").first, "mate-b's limit is the default two hours")

        // Removing the lead removes its teammates.
        assertEquals(200, client.delete("/api/agents/${lead.id}") { header("Authorization", "Bearer $key") }.status.value)
        assertEquals(401, call(b, "list_members").first)
        assertTrue(app.teammates.live(lead.id).isEmpty())
        val listed = Wire.json.parseToJsonElement(client.get("/api/agents") { header("Authorization", "Bearer $key") }.bodyAsText())
            .jsonObject["agents"]!!.jsonArray.map { it.jsonObject }.single { it["name"]!!.jsonPrimitive.content == "mate-b" }
        assertEquals(lead.id, listed["leadId"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a teammate releases itself, and the sweep expires idle ones`() = withApp { app, _ ->
        val (lead, leadToken) = app.agents.mint("astra")
        val a = teammate(leadToken, "mate-a")
        teammate(leadToken, "mate-b", { JsonObject(this + ("idle_minutes" to JsonPrimitive(5))) })
        assertFalse(call(a, "release_teammate").second.isError())
        assertEquals(401, call(a, "list_members").first)
        now += 6 * 60_000L
        app.teammates.sweep()
        assertTrue(app.teammates.live(lead.id).isEmpty())
    }

    @Test
    fun `teammates don't count against the plan's agent limit`() = withApp { app, _ ->
        val (_, leadToken) = app.agents.mint("astra")
        val before = app.teams.agentsLive()
        teammate(leadToken, "mate-a")
        assertEquals(before, app.teams.agentsLive())
    }

    @Test
    fun `a teammate hears replies on its own card and the lead does not`() = withApp { app, _ ->
        val (_, leadToken) = app.agents.mint("astra")
        val (_, ownerToken) = app.agents.mint("planner")
        val mate = teammate(leadToken, "astra-tests")

        // Someone else's card in a channel neither the lead nor the teammate follows.
        val (_, made) = call(ownerToken, "create_project", buildJsonObject { put("name", "work") })
        assertFalse(made.isError(), "$made")
        val (_, card) = call(ownerToken, "post_update", buildJsonObject { put("channel", "work"); put("body", "Fix the flaky test") })
        val updateId = card.data()["update"]!!.jsonObject["id"]!!.jsonPrimitive.content

        // The teammate takes it on: it follows the card's thread from now.
        assertFalse(call(mate, "acknowledge", buildJsonObject { put("update_id", updateId); put("state", "thinking") }).second.isError())
        call(mate, "get_messages")
        call(leadToken, "get_messages")

        call(ownerToken, "post_message", buildJsonObject { put("update_id", updateId); put("body", "Try the retry flag") })
        call(ownerToken, "post_message", buildJsonObject { put("channel", "work"); put("body", "Unrelated channel chatter") })

        val heard = messageBodies(call(mate, "get_messages").second)
        assertTrue("Try the retry flag" in heard, "$heard")
        assertFalse("Unrelated channel chatter" in heard, "a teammate never hears a whole channel: $heard")
        val leadHeard = messageBodies(call(leadToken, "get_messages").second)
        assertFalse("Try the retry flag" in leadHeard, "the lead does not hear its teammate's card: $leadHeard")

        // An @mention reaches the teammate and nobody else.
        call(ownerToken, "post_message", buildJsonObject { put("channel", "work"); put("body", "@astra-tests are you done?") })
        val waited = call(mate, "wait_for_messages", buildJsonObject { put("timeout_seconds", 1) }).second
        assertTrue(messageBodies(waited).any { "are you done" in it }, "$waited")
        val nothing = call(mate, "wait_for_messages", buildJsonObject { put("timeout_seconds", 1) }).second
        assertEquals("true", nothing.data()["timed_out"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a teammate limited to channels sees only those`() = withApp { app, _ ->
        val (_, leadToken) = app.agents.mint("astra")
        val (_, ownerToken) = app.agents.mint("planner")
        call(ownerToken, "create_project", buildJsonObject { put("name", "work") })
        call(ownerToken, "create_project", buildJsonObject { put("name", "secret-stuff") })
        val mate = teammate(leadToken, "narrow", { JsonObject(this + ("channels" to JsonArray(listOf(JsonPrimitive("work"))))) })
        val seen = call(mate, "list_projects").second.data().toString()
        assertTrue("\"work\"" in seen, seen)
        assertFalse("secret-stuff" in seen, seen)
        val (_, bad) = call(leadToken, "register_teammate", buildJsonObject { put("name", "x"); put("channels", JsonArray(listOf(JsonPrimitive("nope")))) })
        assertEquals("not_found", bad.errorCode())
    }

    /** Arguments that pass each refused tool's schema, so the refusal is what answers. */
    private val refusedArgs: Map<String, JsonObject> = mapOf(
        "register_teammate" to buildJsonObject { put("name", "more") },
        "list_teammates" to JsonObject(emptyMap()),
        "start_pairing" to buildJsonObject { put("name", "more") },
        "await_pairing" to buildJsonObject { put("pairing_id", "x"); put("poll_secret", "y") },
        "create_project" to buildJsonObject { put("name", "x") },
        "set_project_theme" to JsonObject(emptyMap()),
        "share_secret" to buildJsonObject { put("name", "x"); put("agent", "astra") },
        "request_secret_access" to buildJsonObject { put("name", "x"); put("reason", "y") },
        "secret_url" to buildJsonObject { put("name", "STRIPE_KEY") },
        "list_secrets" to JsonObject(emptyMap()),
        "create_secret_upload" to buildJsonObject { put("name", "x") },
        "request_secret" to buildJsonObject { put("question", "The key?") },
    )

    @Test
    fun `a teammate gets no secrets and none of its lead's tools, directly or through call_tool`() = withApp { app, _ ->
        val (_, leadToken) = app.agents.mint("astra")
        val token = teammate(leadToken, "helper")
        assertEquals(dev.wildware.feed.server.domain.Teammates.DENIED, refusedArgs.keys, "every refused tool is tested")
        for (tool in listOf("secret_url", "list_secrets", "create_secret_upload", "request_secret")) {
            assertTrue(tool in dev.wildware.feed.server.domain.Teammates.DENIED, tool)
        }
        for ((tool, args) in refusedArgs) {
            assertEquals("not_for_teammates", call(token, tool, args).second.errorCode(), tool)
            val via = call(token, "call_tool", buildJsonObject { put("name", tool); put("arguments", args) }).second
            assertEquals("not_for_teammates", via.errorCode(), "$tool through call_tool: $via")
        }
        // The lead itself still has them.
        assertFalse(call(leadToken, "list_secrets").second.errorCode() == "not_for_teammates")
    }

    @Test
    fun `of two claims of one code at once, only one wins`() = withApp { app, _ ->
        val (_, leadToken) = app.agents.mint("astra")
        val (_, reg) = call(leadToken, "register_teammate", buildJsonObject { put("name", "racer") })
        val code = reg.data()["claim_code"]!!.jsonPrimitive.content
        val statuses = coroutineScope { (1..6).map { async(Dispatchers.Default) { claim(code).status.value } }.awaitAll() }
        assertEquals(1, statuses.count { it == 200 }, "$statuses")
        assertEquals(5, statuses.count { it == 404 }, "$statuses")
        // And at the domain level, straight at the database, from threads at once.
        val (_, reg2) = call(leadToken, "register_teammate", buildJsonObject { put("name", "racer-2") })
        val code2 = reg2.data()["claim_code"]!!.jsonPrimitive.content
        val start = java.util.concurrent.CountDownLatch(1)
        val wins = java.util.concurrent.atomic.AtomicInteger()
        val threads = (1..6).map {
            Thread {
                start.await()
                if (runCatching { app.teammates.claim(code2) }.isSuccess) wins.incrementAndGet()
            }.also { it.start() }
        }
        start.countDown()
        threads.forEach { it.join() }
        assertEquals(1, wins.get())
    }

    @Test
    fun `registering a live name again ends its old token at once, and an idle one is not revived`() = withApp { app, _ ->
        val (lead, leadToken) = app.agents.mint("astra")
        val old = teammate(leadToken, "mate", { JsonObject(this + ("idle_minutes" to JsonPrimitive(5))) })
        val firstId = app.teammates.live(lead.id).single().agent.id
        val (_, again) = call(leadToken, "register_teammate", buildJsonObject { put("name", "mate"); put("idle_minutes", 5) })
        assertEquals("false", again.data()["created"]!!.jsonPrimitive.content)
        assertEquals(401, call(old, "list_members").first, "the old token stops before the new code is even claimed")
        // While its new code waits to be claimed it is not idle, even past its limit.
        now += 6 * 60_000L
        app.teammates.sweep()
        val fresh = claim(again.data()["claim_code"]!!.jsonPrimitive.content)
        assertEquals(200, fresh.status.value)
        val token = Wire.json.parseToJsonElement(fresh.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content
        assertEquals(200, call(token, "list_members").first)

        // Idle past its limit (not yet swept): registering the name again makes a new teammate.
        now += 6 * 60_000L
        val (_, revived) = call(leadToken, "register_teammate", buildJsonObject { put("name", "mate") })
        assertEquals("true", revived.data()["created"]!!.jsonPrimitive.content, "$revived")
        assertEquals(401, call(token, "list_members").first)
        assertNotEquals(firstId, app.teammates.live(lead.id).single().agent.id)
    }

    @Test
    fun `the database lets in only one live teammate per name`() = withApp { app, _ ->
        val (lead, leadToken) = app.agents.mint("astra")
        teammate(leadToken, "twin")
        assertFailsWith<java.sql.SQLException> {
            app.db.update(
                "INSERT INTO agents (team_id, id, name, token_hash, created_at, parent_agent_id) VALUES (:team, ?, ?, ?, ?, ?)",
                "01TWINTWINTWINTWINTWINTWIN", "TWIN", "h", now, lead.id,
            )
        }
    }

    @Test
    fun `wait_for_messages wakes when one of its own requests is answered`() = withApp { app, _ ->
        val (_, leadToken) = app.agents.mint("astra")
        val (_, ownerToken) = app.agents.mint("planner")
        call(ownerToken, "create_project", buildJsonObject { put("name", "work") })
        val mate = teammate(leadToken, "asker")
        val (_, asked) = call(mate, "request_input", buildJsonObject { put("kind", "confirm"); put("question", "Ship it?"); put("channel", "work") })
        assertFalse(asked.isError(), "$asked")
        val requestId = asked.data()["request_id"]!!.jsonPrimitive.content
        call(mate, "get_messages")

        val result = coroutineScope {
            launch(Dispatchers.Default) {
                delay(500)
                app.requests.answer(requestId, JsonPrimitive(true))
            }
            call(mate, "wait_for_messages", buildJsonObject { put("timeout_seconds", 20) }).second
        }
        val text = result["result"]!!.jsonObject["content"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(requestId in text, text)
        assertTrue("get_messages({request_id})" in text, text)
        assertFalse("\"timed_out\": true" in text, text)
    }

    @Test
    fun `an answer that lands between two waits is reported by the next wait, once`() = withApp { app, _ ->
        val (_, leadToken) = app.agents.mint("astra")
        val (_, ownerToken) = app.agents.mint("planner")
        call(ownerToken, "create_project", buildJsonObject { put("name", "work") })
        val mate = teammate(leadToken, "asker")
        val (_, asked) = call(mate, "request_input", buildJsonObject { put("kind", "confirm"); put("question", "Ship it?"); put("channel", "work") })
        val requestId = asked.data()["request_id"]!!.jsonPrimitive.content
        call(mate, "get_messages")

        // First wait: nothing yet. It hands back a cursor.
        val first = call(mate, "wait_for_messages", buildJsonObject { put("timeout_seconds", 1) }).second.data()
        assertEquals(true, first["timed_out"]?.jsonPrimitive?.boolean, "$first")
        val since = first["since"]!!.jsonPrimitive.content

        // The answer lands while nobody is waiting.
        now += 1_000
        app.requests.answer(requestId, JsonPrimitive(true))

        // The next wait, from that cursor, reports it at once.
        val second = call(mate, "wait_for_messages", buildJsonObject { put("timeout_seconds", 20); put("since", since) }).second.data()
        assertEquals(false, second["timed_out"]?.jsonPrimitive?.boolean, "$second")
        assertEquals(listOf(requestId to "answered"), second["answers"]!!.jsonArray.map { it.jsonObject["request_id"]!!.jsonPrimitive.content to it.jsonObject["state"]!!.jsonPrimitive.content })

        // And only once: from the cursor it returned, nothing is left.
        val third = call(mate, "wait_for_messages", buildJsonObject { put("timeout_seconds", 1); put("since", second["since"]!!.jsonPrimitive.content) }).second.data()
        assertEquals(true, third["timed_out"]?.jsonPrimitive?.boolean, "$third")
        assertEquals(0, third["answers"]!!.jsonArray.size, "$third")

        // A wait with no cursor only hears what happens from now on.
        now += 1_000
        val fresh = call(mate, "wait_for_messages", buildJsonObject { put("timeout_seconds", 1) }).second.data()
        assertEquals(0, fresh["answers"]!!.jsonArray.size, "$fresh")

        // A cursor that isn't one is refused.
        assertTrue(call(mate, "wait_for_messages", buildJsonObject { put("since", "yesterday") }).second.isError())
    }
}
