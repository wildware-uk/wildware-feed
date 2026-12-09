package dev.wildware.feed.server.http

import dev.wildware.feed.server.App
import dev.wildware.feed.server.Config
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.domain.Agents
import dev.wildware.feed.server.domain.People
import dev.wildware.feed.server.domain.feed
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** An agent fixes a voice note's transcript (migration 087); the owner declines or edits the fix. */
class FixTranscriptTest {
    private val config = Config(
        dataDir = "unused", adminPasswordHash = "\$argon2id\$x", sessionSecret = "s".repeat(32), tokenSecret = "t".repeat(32),
        publicBaseUrl = "http://127.0.0.1", maxImageBytes = 1, maxVideoBytes = 1, maxFileBytes = 1, holdSeconds = 1,
        apns = null, port = 0, host = "127.0.0.1", origin = "http://127.0.0.1",
    )

    private class Ctx(val app: App, val base: String, val key: String, val alpha: Agents.Agent, val bravo: Agents.Agent, val charlie: Agents.Agent)

    private fun withServer(block: Ctx.() -> Unit) {
        val app = App(config, Database.memory())
        app.feed.projects.create("Web", null, null)
        val (_, key) = app.devices.mint("Phone")
        val server = FeedServer(app).start()
        try {
            Ctx(app, "http://127.0.0.1:${server.port}", key, app.agents.mint("alpha").first, app.agents.mint("bravo").first, app.agents.mint("charlie").first).block()
        } finally {
            server.stop()
            app.close()
        }
    }

    private fun j(text: String): JsonElement = Wire.json.parseToJsonElement(text)

    private fun Ctx.tool(who: Agents.Agent, name: String, args: String): JsonObject = runBlocking {
        app.tools.call(app, who, buildJsonObject { put("name", name); put("arguments", j(args)) }).json
    }

    private fun Ctx.ok(who: Agents.Agent, name: String, args: String): JsonObject {
        val result = tool(who, name, args)
        assertTrue(result["isError"] == null, "$name failed: $result")
        return result["structuredContent"]!!.jsonObject
    }

    private fun Ctx.refused(who: Agents.Agent, args: String, code: String, message: String) {
        val data = tool(who, "fix_transcript", args)["structuredContent"]?.jsonObject ?: error("no structuredContent")
        assertEquals(code, data.s("error"), data.toString())
        assertEquals(message, data.s("message"))
    }

    private val http = HttpClient.newHttpClient()

    private fun Ctx.owner(method: String, path: String, body: String? = null): Pair<Int, JsonObject> = asKey(key, method, path, body)

    /** A person joins the team in [role]; their phone key. */
    private fun Ctx.join(role: People.Role, name: String): Pair<People.Person, String> {
        val (_, token) = app.people.invite(app.people.find(People.FOUNDER)!!, role, "${name.lowercase()}@example.test")
        val person = app.people.accept(token, name, "${name.lowercase()}@example.test", "password for $name")
        return person to app.devices.mint("$name phone", person.id).second
    }

    private fun Ctx.asKey(who: String, method: String, path: String, body: String? = null): Pair<Int, JsonObject> {
        val request = HttpRequest.newBuilder(URI.create("$base$path")).header("Authorization", "Bearer $who")
            .header("Content-Type", "application/json")
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()).build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return response.statusCode() to Wire.json.parseToJsonElement(response.body()).jsonObject
    }

    private fun JsonObject.s(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
    private fun JsonObject.o(key: String) = this[key]!!.jsonObject
    private fun JsonArray.objects() = map { it.jsonObject }

    private fun Ctx.voice(said: String): String =
        owner("POST", "/api/messages", """{"project":"web","body":"$said","source":"voice"}""").second.o("message").s("id")!!

    private fun Ctx.shown(id: String): JsonObject =
        owner("GET", "/api/messages?project=web").second["messages"]!!.jsonArray.objects().first { it.s("id") == id }

    /** What an agent is told now: the bodies of its unread lines. */
    private fun Ctx.unread(who: Agents.Agent): List<String> =
        ok(who, "get_messages", "{}")["messages"]!!.jsonArray.objects().map { it.s("body")!! }

    /** Alpha and bravo hear #web (posting there follows it); charlie never does. */
    private fun Ctx.join() {
        ok(alpha, "post_message", """{"channel":"web","body":"alpha here"}""")
        ok(bravo, "post_message", """{"channel":"web","body":"bravo here"}""")
        unread(alpha); unread(bravo)
    }

    @Test
    fun `an agent fixes the words, the original is kept and a second fix replaces the first`() = withServer {
        join()
        val id = voice("send the wafer to Kathy")
        val first = ok(alpha, "fix_transcript", """{"message_id":"$id","text":"send the waiver to Cathy"}""")
        assertEquals("send the waiver to Cathy", first.o("message").s("body"))

        val fix = shown(id).o("transcriptFix")
        assertEquals("send the wafer to Kathy", fix.s("original"))
        assertEquals(alpha.id, fix.s("by"))
        assertEquals("alpha", fix.s("byName"))
        assertEquals("agent", fix.s("state"))
        assertEquals("send the waiver to Cathy", shown(id).s("body"))
        assertNull(shown(id).s("editedAt"), "a fix is not an edit")

        // The other agent reads the fixed words, and the original is never stored over again.
        assertTrue(unread(bravo).any { it.startsWith("send the waiver to Cathy") })
        ok(bravo, "fix_transcript", """{"message_id":"$id","text":"send the waiver to Cathy today"}""")
        val again = shown(id)
        assertEquals("send the waiver to Cathy today", again.s("body"))
        assertEquals("send the wafer to Kathy", again.o("transcriptFix").s("original"))
        assertEquals("bravo", again.o("transcriptFix").s("byName"))
    }

    @Test
    fun `a fix is refused for what is not a live voice note that reached the agent`() = withServer {
        join()
        val typed = owner("POST", "/api/messages", """{"project":"web","body":"typed"}""").second.o("message").s("id")!!
        refused(alpha, """{"message_id":"$typed","text":"x"}""", "invalid_argument", "only a voice note can be fixed")

        val agents = ok(alpha, "post_message", """{"channel":"web","body":"mine"}""").o("message").s("id")!!
        refused(bravo, """{"message_id":"$agents","text":"x"}""", "invalid_argument", "only a voice note can be fixed")

        val id = voice("hello there")
        app.feed.projects.create("Vault", null, null)
        assertEquals(200, owner("PUT", "/api/projects/vault/access", """{"private":true}""").first)
        val secret = owner("POST", "/api/messages", """{"project":"vault","body":"hush","source":"voice"}""").second.o("message").s("id")!!
        refused(charlie, """{"message_id":"$secret","text":"x"}""", "not_found", "no such message: $secret")
        assertEquals("hush", owner("GET", "/api/messages?project=vault").second["messages"]!!.jsonArray.objects().first { it.s("id") == secret }.s("body"))
        refused(alpha, """{"message_id":"$id","text":"  "}""", "invalid_argument", "text is required")
        assertEquals(true, tool(alpha, "fix_transcript", """{"message_id":"$id","text":"${"a".repeat(10_001)}"}""")["isError"]?.let { (it as JsonPrimitive).content.toBoolean() } ?: true, "too long is refused")
        assertEquals("hello there", shown(id).s("body"))

        assertEquals(200, owner("DELETE", "/api/messages/$id").first)
        refused(alpha, """{"message_id":"$id","text":"x"}""", "not_found", "no such message: $id")
    }

    @Test
    fun `declining restores the original and only the agent that fixed it is told`() = withServer {
        join()
        val id = voice("send the wafer to Kathy")
        ok(alpha, "fix_transcript", """{"message_id":"$id","text":"send the waiver to Cathy"}""")
        unread(alpha); unread(bravo)

        val (status, declined) = owner("POST", "/api/messages/$id/transcript/decline")
        assertEquals(200, status, declined.toString())
        assertEquals("send the wafer to Kathy", declined.o("message").s("body"))
        assertEquals("declined", declined.o("message").o("transcriptFix").s("state"))
        assertEquals("send the wafer to Kathy", shown(id).s("body"))

        val told = unread(alpha)
        assertEquals(1, told.size, told.toString())
        assertTrue("@alpha" in told[0] && "declined your fix" in told[0] && "send the wafer to Kathy" in told[0], told[0])
        assertEquals(emptyList(), unread(bravo), "other agents do not get the line")

        // Nothing is left to answer.
        assertEquals(409, owner("POST", "/api/messages/$id/transcript/decline").first)
        assertEquals(409, owner("POST", "/api/messages/$id/transcript/edit", """{"text":"x"}""").first)
    }

    @Test
    fun `an owner edit sets the body, marks it theirs, and the agent is told`() = withServer {
        join()
        val id = voice("send the wafer to Kathy")
        ok(alpha, "fix_transcript", """{"message_id":"$id","text":"send the waiver to Cathy"}""")
        unread(alpha); unread(bravo)

        assertEquals(400, owner("POST", "/api/messages/$id/transcript/edit", """{"text":"  "}""").first)
        val (status, edited) = owner("POST", "/api/messages/$id/transcript/edit", """{"text":"Send the waiver to Cathy Jones"}""")
        assertEquals(200, status, edited.toString())
        assertEquals("Send the waiver to Cathy Jones", edited.o("message").s("body"))
        val fix = edited.o("message").o("transcriptFix")
        assertEquals("owner", fix.s("state"))
        assertEquals("send the wafer to Kathy", fix.s("original"))

        val told = unread(alpha)
        assertEquals(1, told.size, told.toString())
        assertTrue("@alpha" in told[0] && "Send the waiver to Cathy Jones" in told[0], told[0])
        assertEquals(emptyList(), unread(bravo))

        // The agent cannot override what the owner wrote.
        refused(alpha, """{"message_id":"$id","text":"again"}""", "invalid_argument", "your owner edited this voice note themselves, so it stays as they wrote it")
        assertEquals("Send the waiver to Cathy Jones", shown(id).s("body"))
    }

    @Test
    fun `a voice note nobody fixed has nothing to decline`() = withServer {
        join()
        val id = voice("untouched")
        assertEquals(409, owner("POST", "/api/messages/$id/transcript/decline").first)
        assertEquals("untouched", shown(id).s("body"))
    }

    @Test
    fun `a read-only agent cannot fix a note`() = withServer {
        join()
        val id = voice("hello there")
        assertEquals(200, owner("PUT", "/api/projects/web/access/agent/${alpha.id}", """{"level":"read"}""").first)
        refused(alpha, """{"message_id":"$id","text":"x"}""", "forbidden", "you can read this channel but not post in it: ask someone who manages it for Post")
        assertEquals("hello there", shown(id).s("body"))
    }

    @Test
    fun `decline is for the speaker or an admin and edit for the speaker alone`() = withServer {
        join()
        val (sam, samKey) = join(People.Role.MEMBER, "Sam")
        val (_, rinKey) = join(People.Role.MEMBER, "Rin")
        val (_, adaKey) = join(People.Role.ADMIN, "Ada")
        val said = { text: String -> asKey(samKey, "POST", "/api/messages", """{"project":"web","body":"$text","source":"voice"}""").second.o("message").s("id")!! }
        val id = said("send the wafer")
        ok(alpha, "fix_transcript", """{"message_id":"$id","text":"send the waiver"}""")
        assertEquals(403, asKey(rinKey, "POST", "/api/messages/$id/transcript/decline").first)
        assertEquals(403, asKey(rinKey, "POST", "/api/messages/$id/transcript/edit", """{"text":"x"}""").first)
        assertEquals(403, asKey(adaKey, "POST", "/api/messages/$id/transcript/edit", """{"text":"x"}""").first)
        assertEquals(403, owner("POST", "/api/messages/$id/transcript/edit", """{"text":"x"}""").first)
        assertEquals("send the waiver", shown(id).s("body"))
        assertEquals(200, asKey(adaKey, "POST", "/api/messages/$id/transcript/decline").first)
        assertEquals("send the wafer", shown(id).s("body"))

        val second = said("send the wafer again")
        ok(alpha, "fix_transcript", """{"message_id":"$second","text":"send the waiver"}""")
        assertEquals(200, asKey(samKey, "POST", "/api/messages/$second/transcript/edit", """{"text":"send the waiver"}""").first)
        assertEquals(sam.id, shown(second).s("userId"))
    }

    @Test
    fun `after a decline or the owner's edit no agent can fix the note again`() = withServer {
        join()
        val declined = voice("one")
        ok(alpha, "fix_transcript", """{"message_id":"$declined","text":"won"}""")
        assertEquals(200, owner("POST", "/api/messages/$declined/transcript/decline").first)
        refused(bravo, """{"message_id":"$declined","text":"won"}""", "invalid_argument", "the owner declined a fix to this note")
        assertEquals("one", shown(declined).s("body"))
        assertTrue(!unread(bravo).any { "fix_transcript" in it }, "no hint once it is settled")

        val edited = voice("two")
        ok(alpha, "fix_transcript", """{"message_id":"$edited","text":"too"}""")
        assertEquals(200, owner("POST", "/api/messages/$edited/transcript/edit", """{"text":"to"}""").first)
        refused(bravo, """{"message_id":"$edited","text":"too"}""", "invalid_argument", "your owner edited this voice note themselves, so it stays as they wrote it")
    }

    @Test
    fun `the hint to fix goes away once a note is fixed, and a person's own edit settles it`() = withServer {
        join()
        val open = voice("three")
        assertTrue(unread(alpha).any { "fix_transcript" in it })
        ok(alpha, "fix_transcript", """{"message_id":"$open","text":"free"}""")
        assertEquals(200, owner("PATCH", "/api/messages/$open", """{"body":"my own words"}""").first)
        val fix = shown(open).o("transcriptFix")
        assertEquals("owner", fix.s("state"))
        assertEquals(409, owner("POST", "/api/messages/$open/transcript/decline").first)
        refused(bravo, """{"message_id":"$open","text":"free"}""", "invalid_argument", "your owner edited this voice note themselves, so it stays as they wrote it")

        val plain = voice("four")
        assertEquals(200, owner("PATCH", "/api/messages/$plain", """{"body":"4"}""").first)
        refused(alpha, """{"message_id":"$plain","text":"for"}""", "invalid_argument", "your owner edited this voice note themselves, so it stays as they wrote it")
    }

    @Test
    fun `an owner's edit or decline works out mentions, an agent's fix does not`() = withServer {
        join()
        val id = voice("ask the team")
        ok(alpha, "fix_transcript", """{"message_id":"$id","text":"ask @charlie"}""")
        val count = { app.db.one("SELECT COUNT(*) FROM message_mentions WHERE team_id = :team AND message_id = ?", id) { it.getInt(1) }!! }
        assertEquals(0, count(), "an agent cannot pull others in under the person's name")
        assertEquals(200, owner("POST", "/api/messages/$id/transcript/edit", """{"text":"ask @charlie now"}""").first)
        assertEquals(1, count())
    }
}
