package dev.wildware.feed.server.http

import dev.wildware.feed.server.App
import dev.wildware.feed.server.Config
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.domain.AgentWork
import dev.wildware.feed.server.domain.Agents
import dev.wildware.feed.server.domain.MessageRow
import dev.wildware.feed.server.domain.Messages
import dev.wildware.feed.server.domain.feed
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * One responder per thread (docs/THREAD_RESPONDER.md): a person's message is `addressed` to the
 * agent that answers the thread and to any agent it @names, and `fyi` to every other agent that
 * hears it. A claim ("thinking") tells the rest someone has it. Agents' own lines are untouched.
 */
class ThreadResponderTest {
    private val config = Config(
        dataDir = "unused", adminPasswordHash = "\$argon2id\$x", sessionSecret = "s".repeat(32), tokenSecret = "t".repeat(32),
        publicBaseUrl = "https://dashboard.example.com", maxImageBytes = 1, maxVideoBytes = 1, maxFileBytes = 1, holdSeconds = 1,
        apns = null, port = 0, host = "127.0.0.1", origin = "http://127.0.0.1",
    )

    private class Ctx(val app: App, val rover: Agents.Agent, val scout: Agents.Agent, val pixel: Agents.Agent)

    private var now = 1_700_000_000_000L

    private fun postgres(): Database {
        val url = System.getenv("PG_TEST_URL")
        org.junit.jupiter.api.Assumptions.assumeTrue(!url.isNullOrBlank(), "PG_TEST_URL not set")
        val schema = "t_" + java.util.UUID.randomUUID().toString().replace("-", "")
        Database.postgresConnection(url!!, null).use { c -> c.createStatement().use { it.execute("CREATE SCHEMA \"$schema\"") } }
        return Database.openPostgres(url, schema = schema, onClose = {
            Database.postgresConnection(url, null).use { c -> c.createStatement().use { it.execute("DROP SCHEMA \"$schema\" CASCADE") } }
        })
    }

    private fun withApp(db: Database = Database.memory(), block: Ctx.() -> Unit) {
        val app = App(config, db, clock = { now })
        try {
            app.feed.projects.create("Web", null, null)
            val (rover, _) = app.agents.mint("Rover")
            val (scout, _) = app.agents.mint("Scout")
            val (pixel, _) = app.agents.mint("Pixel")
            val ctx = Ctx(app, rover, scout, pixel)
            // Everyone hears the channel, so every line here reaches all three.
            for (a in listOf(rover, scout, pixel)) ctx.ok("subscribe", """{"channel":"web"}""", a)
            ctx.block()
        } finally {
            app.close()
        }
    }

    private fun j(text: String): JsonElement = Wire.json.parseToJsonElement(text)

    private fun Ctx.ok(name: String, args: String, by: Agents.Agent): JsonObject {
        val result = runBlocking { app.tools.call(app, by, buildJsonObject { put("name", name); put("arguments", j(args)) }).json }
        assertTrue(result["isError"] == null, "$name failed: $result")
        return result["structuredContent"]!!.jsonObject
    }

    private fun Ctx.summary(name: String, args: String, by: Agents.Agent): String {
        val result = runBlocking { app.tools.call(app, by, buildJsonObject { put("name", name); put("arguments", j(args)) }).json }
        return result["content"]!!.jsonArray[0].jsonObject.s("text")!!
    }

    private fun JsonObject.s(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

    private fun Ctx.person(body: String, updateId: String? = null, replyTo: String? = null, answers: String? = null, project: String? = null): MessageRow {
        now += 1_000
        return app.feed.messages.post(Messages.Post(author = Messages.HUMAN, body = body, updateId = updateId, replyTo = replyTo, answers = answers, project = project))
    }

    /** What [by] reads of message [id] in get_messages (peeking, so nothing is marked read). */
    private fun Ctx.read(id: String, by: Agents.Agent): JsonObject =
        ok("get_messages", """{"mark_read":false}""", by)["messages"]!!.jsonArray.map { it.jsonObject }.first { it.s("id") == id }

    /** The agent stream's line for message [m], as [by]'s channel bridge would show it. */
    private fun Ctx.streamed(m: MessageRow, by: Agents.Agent): JsonObject {
        val line = app.work.find(m.id)!!
        return messageItem(app, line, by.id)
    }

    private fun Ctx.update(by: Agents.Agent = rover): String = ok("post_update", """{"channel":"web","body":"Deploying the checkout fix"}""", by)["update"]!!.jsonObject.s("id")!!

    private fun sqlite(test: Ctx.() -> Unit) = withApp(block = test)
    private fun pg(test: Ctx.() -> Unit) = withApp(postgres(), test)

    // ---- the default responder -----------------------------------------------------------------

    private val defaultResponder: Ctx.() -> Unit = {
        val updateId = update()
        val m = person("how is it going?", updateId = updateId)
        val forRover = read(m.id, rover)
        assertEquals("addressed", forRover.s("role"))
        assertEquals("Rover", forRover.s("responder"))
        val forScout = read(m.id, scout)
        assertEquals("fyi", forScout.s("role"))
        assertEquals("Rover", forScout.s("responder"))
        // The words are the person's own in get_messages; the summary says what fyi means.
        assertEquals("how is it going?", forScout.s("body"))
        assertTrue("Rover is handling" in summary("get_messages", """{"mark_read":false}""", scout))

        // The stream's line carries the role, and says it in the words a bridge shows.
        val toScout = streamed(m, scout)
        assertEquals("fyi", toScout.s("role"))
        assertTrue(toScout.s("body")!!.startsWith("how is it going?\n\n(fyi: Rover is handling this thread."), toScout.s("body"))
        val toRover = streamed(m, rover)
        assertEquals("addressed", toRover.s("role"))
        assertEquals("how is it going?", toRover.s("body"))
    }

    @Test fun `on SQLite the card's author answers its thread and the rest get fyi`() = sqlite(defaultResponder)

    @Test fun `on Postgres the card's author answers its thread and the rest get fyi`() = pg(defaultResponder)

    // ---- a single @mention hands the thread over -------------------------------------------------

    private val handover: Ctx.() -> Unit = {
        val updateId = update()
        val ask = person("@Scout can you write the release note?", updateId = updateId)
        assertEquals("addressed", read(ask.id, scout).s("role"))
        assertEquals("Scout", read(ask.id, scout).s("responder"))
        // Rover is no longer the one to answer, even on its own card.
        assertEquals("fyi", read(ask.id, rover).s("role"))
        assertEquals("fyi", read(ask.id, pixel).s("role"))

        // From then on, with no @mention.
        val next = person("make it short", updateId = updateId)
        assertEquals("addressed", read(next.id, scout).s("role"))
        assertEquals("fyi", read(next.id, rover).s("role"))
        assertTrue("Scout is handling" in streamed(next, rover).s("body")!!)

        // Two names hand nothing over: both are addressed, and so is the responder; the third agent is fyi.
        val both = person("@Rover @Pixel thoughts?", updateId = updateId)
        assertEquals("addressed", read(both.id, rover).s("role"))
        assertEquals("addressed", read(both.id, pixel).s("role"))
        assertEquals("addressed", read(both.id, scout).s("role"))
        assertEquals("Scout", read(both.id, rover).s("responder"))

        // The whole-thread read says who answers now.
        val thread = ok("get_messages", """{"update_id":"$updateId"}""", rover)["thread"]!!.jsonObject
        assertEquals("Scout", thread["responder"]!!.jsonObject.s("agent_name"))
        assertEquals("fyi", ok("get_messages", """{"update_id":"$updateId"}""", rover)["messages"]!!.jsonArray
            .map { it.jsonObject }.first { it.s("id") == next.id }.s("role"))
    }

    @Test fun `on SQLite a person naming one agent makes it the responder from then on`() = sqlite(handover)

    @Test fun `on Postgres a person naming one agent makes it the responder from then on`() = pg(handover)

    // ---- @everyone and @here ------------------------------------------------------------------------

    @Test
    fun `everyone is addressed by @everyone, which hands nothing over`() = sqlite {
        val updateId = update()
        val all = person("@everyone please read this", updateId = updateId)
        for (a in listOf(rover, scout, pixel)) assertEquals("addressed", read(all.id, a).s("role"), a.name)
        val after = person("thanks all", updateId = updateId)
        assertEquals("addressed", read(after.id, rover).s("role"))
        assertEquals("fyi", read(after.id, scout).s("role"))
    }

    // ---- claims -----------------------------------------------------------------------------------------

    private val claims: Ctx.() -> Unit = {
        // A person's post straight into the channel: no card author, nobody yet, so all are addressed.
        val post = person("the checkout page is slow", project = "web")
        for (a in listOf(rover, scout, pixel)) {
            assertEquals("addressed", read(post.id, a).s("role"), a.name)
            assertNull(read(post.id, a).s("responder"))
        }
        // Rover was handed it before the claim.
        ok("get_messages", "{}", rover)

        now += 1_000
        ok("acknowledge", """{"message_id":"${post.id}","state":"thinking"}""", scout)
        val forRover = read(post.id, pixel)
        assertEquals("Scout", forRover.s("claimed_by"))
        // The claim makes Scout the responder: the rest hold back.
        assertEquals("fyi", forRover.s("role"))
        assertEquals("Scout", forRover.s("responder"))
        assertEquals("addressed", read(post.id, scout).s("role"))

        // The live event: to every other agent it reached, read or not, and never to Scout.
        val payload = buildJsonObject { put("agentId", scout.id); put("messageId", post.id); put("state", "thinking") }
        val frame = claimFrame(app, rover.id, null, payload)
        assertNotNull(frame)
        assertTrue(frame.startsWith("event: claim\n"), frame)
        val data = j(frame.substringAfter("data: ").trim()).jsonObject
        assertEquals("Scout", data.s("claimed_by"))
        assertEquals(post.id, data.s("message_id"))
        assertEquals("fyi", data.s("role"))
        assertNotNull(claimFrame(app, pixel.id, null, payload))
        assertNull(claimFrame(app, scout.id, null, payload))

        // A second agent saying "thinking" is no new claim.
        now += 1_000
        ok("acknowledge", """{"message_id":"${post.id}","state":"thinking"}""", rover)
        val late = buildJsonObject { put("agentId", rover.id); put("messageId", post.id); put("state", "thinking") }
        assertNull(claimFrame(app, pixel.id, null, late))
        assertEquals("Scout", read(post.id, pixel).s("claimed_by"))

        // Later lines in the thread go to Scout, who took it.
        val more = person("it's the images", replyTo = post.id)
        assertEquals("addressed", read(more.id, scout).s("role"))
        assertEquals("fyi", read(more.id, pixel).s("role"))

        // Named and claimed by someone else: still asked, told not to duplicate.
        val named = person("@Pixel can you check the CDN too?", replyTo = post.id)
        now += 1_000
        ok("acknowledge", """{"message_id":"${named.id}","state":"thinking"}""", scout)
        val toPixel = read(named.id, pixel)
        assertEquals("addressed", toPixel.s("role"))
        assertEquals("Scout", toPixel.s("claimed_by"))
        assertTrue("claimed by Scout" in summary("get_messages", """{"mark_read":false}""", pixel))
        assertTrue("Scout is already on this too" in streamed(named, pixel).s("body")!!)
    }

    @Test fun `on SQLite a claim tells the other agents and holds them back`() = sqlite(claims)

    @Test fun `on Postgres a claim tells the other agents and holds them back`() = pg(claims)

    // ---- other ways of being addressed ---------------------------------------------------------------

    @Test
    fun `answering an agent's line, or assigning it, addresses that agent`() = sqlite {
        val updateId = update()
        val scoutLine = ok("post_message", """{"update_id":"$updateId","body":"I can help with the copy"}""", scout)["message"]!!.jsonObject.s("id")!!
        val reply = person("yes please", updateId = updateId, answers = scoutLine)
        assertEquals("addressed", read(reply.id, scout).s("role"))
        assertEquals("addressed", read(reply.id, rover).s("role"))
        assertEquals("fyi", read(reply.id, pixel).s("role"))

        // Assigned to Pixel: Pixel answers the card from now on.
        ok("assign_work", """{"update_id":"$updateId","assignees":["Pixel"]}""", rover)
        val next = person("status?", updateId = updateId)
        assertEquals("addressed", read(next.id, pixel).s("role"))
        assertEquals("Pixel", read(next.id, pixel).s("responder"))
        assertEquals("fyi", read(next.id, rover).s("role"))
    }

    @Test
    fun `a revoked responder hands the thread on`() = sqlite {
        val updateId = update()
        app.agents.revoke(rover.id)
        val m = person("anyone?", updateId = updateId)
        // No author left to answer: nobody claimed, so everyone still here is addressed.
        assertEquals("addressed", read(m.id, scout).s("role"))
        assertNull(read(m.id, scout).s("responder"))
    }

    // ---- agents' own lines keep today's behaviour -------------------------------------------------

    @Test
    fun `lines agents write carry no role and keep their words`() = sqlite {
        val updateId = update()
        val line = ok("post_message", """{"update_id":"$updateId","body":"deployed to staging"}""", rover)["message"]!!.jsonObject.s("id")!!
        val forScout = read(line, scout)
        assertNull(forScout["role"])
        assertNull(forScout["responder"])
        assertNull(forScout["claimed_by"])
        val streamedLine = messageItem(app, app.work.find(line)!!, scout.id)
        assertNull(streamedLine["role"])
        assertEquals("deployed to staging", streamedLine.s("body"))
        // A claim on an agent's line sends no claim event.
        ok("acknowledge", """{"message_id":"$line","state":"thinking"}""", scout)
        assertNull(claimFrame(app, pixel.id, null, buildJsonObject { put("agentId", scout.id); put("messageId", line); put("state", "thinking") }))
    }

    @Test
    fun `a line on a task carries the addressed role to everyone`() = sqlite {
        // Lines with no thread (legacy task notes) have no responder: everyone is addressed, as before.
        val m = person("hello", project = "web")
        val line = AgentWork.Line(m.seq, m.id, m.projectId, null, "t1", null, null, null, m.author, m.body, m.createdAt, null)
        val item = messageItem(app, line, scout.id)
        assertEquals("addressed", item.s("role"))
        assertEquals("hello", item.s("body"))
    }
}
