package dev.wildware.feed.server.http

import dev.wildware.feed.server.App
import dev.wildware.feed.server.Config
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.domain.Agents
import dev.wildware.feed.server.domain.Messages
import dev.wildware.feed.server.domain.feed
import dev.wildware.feed.server.mcp.Discovery
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The lean MCP reads: skip_to_now, brief, only_mine, read_doc sections, short describe_tools, catch_up, needs_you. */
class LeanMcpTest {
    private val dir = Files.createTempDirectory("lean-mcp").toFile()
    private val config = Config(
        dataDir = dir.path, adminPasswordHash = "\$argon2id\$x", sessionSecret = "s".repeat(32), tokenSecret = "t".repeat(32),
        publicBaseUrl = "http://127.0.0.1", maxImageBytes = 1_000_000, maxVideoBytes = 1_000_000, maxFileBytes = 1_000_000, holdSeconds = 1,
        apns = null, port = 0, host = "127.0.0.1", origin = "http://127.0.0.1",
    )

    private fun json(v: Any): JsonElement = when (v) {
        is Boolean -> JsonPrimitive(v)
        is Int -> JsonPrimitive(v)
        is JsonElement -> v
        else -> JsonPrimitive(v.toString())
    }

    private fun call(app: App, agent: Agents.Agent, name: String, vararg args: Pair<String, Any>): JsonObject = runBlocking {
        val arguments = buildJsonObject { for ((k, v) in args) put(k, json(v)) }
        app.tools.call(app, agent, buildJsonObject { put("name", JsonPrimitive(name)); put("arguments", arguments) }).json
    }

    private fun describe(app: App, agent: Agents.Agent, names: List<String>, full: Boolean = false): JsonArray = runBlocking {
        val arguments = buildJsonObject { put("names", JsonArray(names.map(::JsonPrimitive))); if (full) put("full", JsonPrimitive(true)) }
        val result = Discovery.call(app, agent, buildJsonObject { put("name", JsonPrimitive("describe_tools")); put("arguments", arguments) }).json
        assertNull(result["isError"], result.toString())
        result["structuredContent"]!!.jsonObject["tools"]!!.jsonArray
    }

    private fun tool(app: App, agent: Agents.Agent, name: String, vararg args: Pair<String, Any>): JsonObject {
        val result = call(app, agent, name, *args)
        assertNull(result["isError"], "$name failed: $result")
        return result
    }

    private val JsonObject.structured get() = this["structuredContent"]!!.jsonObject
    private val JsonElement.s get() = jsonPrimitive.content
    private fun JsonObject.messages() = structured["messages"]!!.jsonArray.map { it.jsonObject }
    private fun JsonObject.text() = this["content"]!!.jsonArray[0].jsonObject["text"]!!.s

    private fun withApp(test: (App) -> Unit) {
        val app = App(config, Database.memory())
        try { test(app) } finally { app.close() }
    }

    private fun human(app: App, body: String, updateId: String? = null) =
        app.feed.messages.post(Messages.Post(author = Messages.HUMAN, body = body, project = "web", updateId = updateId))

    @Test
    fun `skip_to_now moves the cursor to the newest message and hands over nothing`() = withApp { app ->
        val (alpha, _) = app.agents.mint("alpha")
        app.feed.projects.create("Web", null, null)
        tool(app, alpha, "subscribe", "channel" to "web")
        repeat(25) { human(app, "line $it") }

        val skipped = tool(app, alpha, "get_messages", "skip_to_now" to true)
        assertEquals("25", skipped.structured["skipped"]!!.s)
        assertEquals("0", skipped.structured["unread"]!!.s)
        assertNull(skipped.structured["messages"])
        // Nothing is waiting afterwards; a new line is.
        assertEquals(0, tool(app, alpha, "get_messages").messages().size)
        human(app, "after")
        assertEquals(listOf("after"), tool(app, alpha, "get_messages").messages().map { it["body"]!!.s })
        // Skipping again with nothing unread says so.
        assertEquals("0", tool(app, alpha, "get_messages", "skip_to_now" to true).structured["skipped"]!!.s).also { assertEquals(0, tool(app, alpha, "get_messages").messages().size) }
    }

    @Test
    fun `brief gives short lines and every read leaves out null and empty fields`() = withApp { app ->
        val (alpha, _) = app.agents.mint("alpha")
        app.feed.projects.create("Web", null, null)
        tool(app, alpha, "subscribe", "channel" to "web")
        val long = "x".repeat(300)
        human(app, long)
        human(app, "short one")

        val brief = tool(app, alpha, "get_messages", "brief" to true, "mark_read" to false).messages()
        val first = brief[0]
        assertEquals(161, first["text"]!!.s.length)
        assertTrue(first["text"]!!.s.endsWith("…"))
        assertEquals("short one", brief[1]["text"]!!.s)
        assertEquals("owner", first["author_name"]!!.s)
        assertEquals("web", first["channel"]!!.s)
        assertEquals("0", first["files"]!!.s)
        assertEquals("message", first["thread"]!!.jsonObject["kind"]!!.s)
        for (key in listOf("in_reply_to", "attachments", "refs", "body", "update_id", "task_id")) assertFalse(key in first, key)

        // The full read leaves out what is null or empty, but keeps what is there.
        val full = tool(app, alpha, "get_messages", "mark_read" to false).messages()[0]
        for (key in listOf("update_id", "task_id", "attachments", "refs")) assertFalse(key in full, "$key should be left out: $full")
        assertEquals(long, full["body"]!!.s)
    }

    @Test
    fun `only_mine leaves out fyi lines but marks them read`() = withApp { app ->
        val (rover, _) = app.agents.mint("rover")
        val (scout, _) = app.agents.mint("scout")
        app.feed.projects.create("Web", null, null)
        tool(app, rover, "subscribe", "channel" to "web")
        tool(app, scout, "subscribe", "channel" to "web")
        val updateId = tool(app, rover, "post_update", "channel" to "web", "body" to "Deploying")
            .structured["update"]!!.jsonObject["id"]!!.s
        human(app, "how is it going?", updateId)

        val read = tool(app, scout, "get_messages", "only_mine" to true, "brief" to true)
        assertEquals(0, read.messages().size)
        assertEquals("1", read.structured["fyi_skipped"]!!.s)
        // Marked read all the same.
        assertEquals("0", read.structured["unread"]!!.s)
        assertEquals(0, tool(app, scout, "get_messages").messages().size)
        // The responder still gets it.
        assertEquals(1, tool(app, rover, "get_messages", "only_mine" to true).messages().size)
    }

    private val doc = """
        |# Plan
        |intro
        |## Goals
        |goal text
        |### Detail
        |deep text
        |## Risks
        |risk text
        |```
        |# not a heading
        |```
    """.trimMargin()

    @Test
    fun `read_doc gives one section or the outline`() = withApp { app ->
        val (alpha, _) = app.agents.mint("alpha")
        app.feed.projects.create("Web", null, null)
        tool(app, alpha, "create_doc", "channel" to "web", "title" to "Plan", "body" to doc)

        val whole = tool(app, alpha, "read_doc", "channel" to "web", "title" to "Plan")
        assertTrue("links" in whole.structured)

        // Case-insensitive, any level; a section runs to the next heading of the same or higher level.
        val goals = tool(app, alpha, "read_doc", "channel" to "web", "title" to "Plan", "section" to "gOALS")
        val body = goals.structured["doc"]!!.jsonObject["body"]!!.s
        assertEquals("## Goals\ngoal text\n### Detail\ndeep text", body)
        assertFalse("links" in goals.structured)
        assertFalse("linked_from" in goals.structured)
        assertEquals("### Detail\ndeep text", tool(app, alpha, "read_doc", "channel" to "web", "title" to "Plan", "section" to "detail").structured["doc"]!!.jsonObject["body"]!!.s)
        assertTrue("links" in tool(app, alpha, "read_doc", "channel" to "web", "title" to "Plan", "section" to "Risks", "links" to true).structured)

        // Unknown: invalid_argument, with the headings.
        val unknown = call(app, alpha, "read_doc", "channel" to "web", "title" to "Plan", "section" to "Nope")
        assertEquals("true", unknown["isError"]?.s)
        val message = unknown.toString()
        assertTrue("invalid_argument" in message, message)
        assertTrue("Goals" in message && "Risks" in message && "Detail" in message, message)
        assertFalse("not a heading" in message)

        // Outline: headings and sizes, no body.
        val outline = tool(app, alpha, "read_doc", "channel" to "web", "title" to "Plan", "outline" to true)
        val doc = outline.structured["doc"]!!.jsonObject
        assertNull(doc["body"])
        val rows = doc["outline"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("Plan", "Goals", "Detail", "Risks"), rows.map { it["heading"]!!.s })
        assertEquals(listOf(1, 2, 3, 2), rows.map { it["level"]!!.s.toInt() })
        assertEquals("## Goals\ngoal text\n### Detail\ndeep text\n".length, rows[1]["size"]!!.s.toInt())
        assertFalse("links" in outline.structured)
    }

    @Test
    fun `describe_tools is short by default and whole with full`() = withApp { app ->
        val (alpha, _) = app.agents.mint("alpha")
        val names = app.tools.advertised.map { it.jsonObject["name"]!!.s }
        assertTrue("catch_up" in names)
        for (chunk in names.chunked(20)) {
            val short = describe(app, alpha, chunk)
            val full = describe(app, alpha, chunk, full = true)
            for ((s, f) in short.zip(full)) {
                val name = s.jsonObject["name"]!!.s
                val text = s.jsonObject["description"]!!.s
                assertTrue(text.length <= Discovery.SHORT_MAX, "$name short is ${text.length}")
                assertTrue(text.endsWith("(describe_tools with full: true for more)"), name)
                assertEquals(s.jsonObject["inputSchema"], f.jsonObject["inputSchema"], name)
                assertEquals(app.tools.advertised.first { it.jsonObject["name"]!!.s == name }.jsonObject["description"]!!.s, f.jsonObject["description"]!!.s)
            }
        }
        // The hand-written ones name their arguments.
        val getMessages = describe(app, alpha, listOf("get_messages"))[0].jsonObject["description"]!!.s
        assertTrue("skip_to_now" in getMessages && "only_mine" in getMessages && "brief" in getMessages)
    }

    @Test
    fun `catch_up groups unread by thread, counts what needs you and moves no cursor`() = withApp { app ->
        val (rover, _) = app.agents.mint("rover")
        val (scout, _) = app.agents.mint("scout")
        app.feed.projects.create("Web", null, null)
        tool(app, rover, "subscribe", "channel" to "web")
        tool(app, scout, "subscribe", "channel" to "web")
        val updateId = tool(app, rover, "post_update", "channel" to "web", "body" to "Deploying", "title" to "Deploy the fix")
            .structured["update"]!!.jsonObject["id"]!!.s
        human(app, "how is it going?", updateId)
        human(app, "and another thing", updateId)
        human(app, "an unrelated note")
        human(app, "@scout please look", null)

        val roverView = tool(app, rover, "catch_up")
        val threads = roverView.structured["threads"]!!.jsonArray.map { it.jsonObject }
        val deploy = threads.single { it["id"]!!.s == updateId }
        assertEquals("update", deploy["kind"]!!.s)
        assertEquals("2", deploy["unread"]!!.s)
        assertEquals("2", deploy["needs_you"]!!.s)
        assertEquals("Deploy the fix", deploy["title_or_first_line"]!!.s)
        assertEquals("web", deploy["channel"]!!.s)
        assertEquals("owner", deploy["last_author"]!!.s)
        // Nothing was read: the same call, and then a real read, still find everything.
        assertEquals(roverView.structured["threads"], tool(app, rover, "catch_up").structured["threads"])
        assertEquals(4, tool(app, rover, "get_messages", "mark_read" to false, "limit" to 50).messages().size)

        // The thread a mention names, for scout.
        val scoutThreads = tool(app, scout, "catch_up").structured["threads"]!!.jsonArray.map { it.jsonObject }
        assertTrue(scoutThreads.any { it["title_or_first_line"]!!.s.startsWith("@scout") && it["needs_you"]!!.s == "1" })
        assertEquals("0", scoutThreads.single { it["id"]!!.s == updateId }["needs_you"]!!.s)
    }

    @Test
    fun `catch_up lists my open questions and caps the threads at thirty`() = withApp { app ->
        val (alpha, _) = app.agents.mint("alpha")
        app.feed.projects.create("Web", null, null)
        tool(app, alpha, "subscribe", "channel" to "web")
        tool(app, alpha, "request_input", "kind" to "confirm", "question" to "Ship it?", "channel" to "web")
        repeat(34) { human(app, "note $it") }

        val view = tool(app, alpha, "catch_up")
        assertEquals(30, view.structured["threads"]!!.jsonArray.size)
        assertEquals("4", view.structured["more"]!!.s)
        // Newest first.
        assertEquals("note 33", view.structured["threads"]!!.jsonArray[0].jsonObject["title_or_first_line"]!!.s)
        val mine = view.structured["my_requests"]!!.jsonArray.single().jsonObject
        assertEquals("Ship it?", mine["question"]!!.s)
        assertEquals("pending", mine["state"]!!.s)
    }

    @Test
    fun `the work count says how many need you and leads its sentence with it`() = withApp { app ->
        val (rover, _) = app.agents.mint("rover")
        app.feed.projects.create("Web", null, null)
        tool(app, rover, "subscribe", "channel" to "web")
        val updateId = tool(app, rover, "post_update", "channel" to "web", "body" to "Deploying")
            .structured["update"]!!.jsonObject["id"]!!.s
        human(app, "how is it going?", updateId)
        // Chatter from another agent: unread, but not for rover.
        val (scout, _) = app.agents.mint("scout")
        repeat(3) { app.feed.messages.post(Messages.Post(author = "agent:${scout.id}", body = "chatter $it", project = "web")) }

        val counts = app.work.countWork(rover.id)
        assertEquals(4, counts.unreadMessages)
        assertEquals(1, counts.needsYou)
        assertTrue(counts.text.startsWith("1 need you, 3 other unread"), counts.text)
        // The heartbeat carries it too, and leads with it.
        val session = tool(app, rover, "register_session").structured["session_id"]!!.s
        val beat = tool(app, rover, "heartbeat", "session_id" to session)
        assertEquals("1", beat.structured["needs_you"]!!.s)
        assertTrue("Waiting for you: 1 need you, 3 other unread" in beat.text(), beat.text())
    }

    @Test
    fun `needs-you checks the newest threads first and says at least when it could not check all`() = withApp { app ->
        val (rover, _) = app.agents.mint("rover")
        app.feed.projects.create("Web", null, null)
        tool(app, rover, "subscribe", "channel" to "web")
        // Forty separate owner threads, none with a responder: each is addressed to everyone.
        repeat(40) { human(app, "question $it") }
        val lines = app.work.unread(rover.id, 200, null)
        val need = app.work.needing(rover.id, lines, 5)
        assertEquals(5, need.ids.size)
        assertEquals(35, need.unchecked)
        assertFalse(need.exact)
        // The five checked are the newest five.
        assertEquals(lines.takeLast(5).map { it.id }.toSet(), need.ids)
        // Past the lookback the count is "at least", never "none".
        val (scout, _) = app.agents.mint("scout")
        repeat(205) { app.feed.messages.post(Messages.Post(author = "agent:${scout.id}", body = "noise $it", project = "web")) }
        val counts = app.work.countWork(rover.id)
        assertFalse(counts.needsYouExact)
        assertTrue(counts.text.startsWith("some may need you") || counts.text.startsWith("unread") || "at least" in counts.text || "may need you" in counts.text, counts.text)
        assertFalse("none of" in counts.text, counts.text)
    }

    @Test
    fun `a hand-over to another agent does not recount this agent's work`() {
        fun event(type: String, agent: String) = dev.wildware.feed.server.events.AppEvent(type, 1, "t", buildJsonObject { put("agentId", JsonPrimitive(agent)) })
        assertFalse(changesCounts("a1", event("message.delivered", "a2")))
        assertFalse(changesCounts("a1", event("message.delivered", "a1")))
        assertTrue(changesCounts("a1", event("messages.read", "a1")))
    }

    @Test
    fun `skip_to_now says how many of the skipped needed the agent`() = withApp { app ->
        val (rover, _) = app.agents.mint("rover")
        app.feed.projects.create("Web", null, null)
        tool(app, rover, "subscribe", "channel" to "web")
        val (scout, _) = app.agents.mint("scout")
        repeat(5) { app.feed.messages.post(Messages.Post(author = "agent:${scout.id}", body = "noise $it", project = "web")) }
        val asked = human(app, "rover, are you there?")
        val skipped = tool(app, rover, "get_messages", "skip_to_now" to true)
        assertEquals("1", skipped.structured["needs_you_skipped"]!!.s)
        assertEquals(listOf(asked.id), skipped.structured["needs_you_message_ids"]!!.jsonArray.map { it.s })
        assertTrue("needed you" in skipped.text(), skipped.text())
    }

    @Test
    fun `catch_up thread counts never add up to more than the total`() = withApp { app ->
        val (rover, _) = app.agents.mint("rover")
        app.feed.projects.create("Web", null, null)
        tool(app, rover, "subscribe", "channel" to "web")
        val first = tool(app, rover, "post_update", "channel" to "web", "body" to "One").structured["update"]!!.jsonObject["id"]!!.s
        val second = tool(app, rover, "post_update", "channel" to "web", "body" to "Two").structured["update"]!!.jsonObject["id"]!!.s
        human(app, "a", first); human(app, "b", first); human(app, "c", second); human(app, "d")
        val view = tool(app, rover, "catch_up")
        val threads = view.structured["threads"]!!.jsonArray.map { it.jsonObject }
        assertEquals(view.structured["needs_you"]!!.s.toInt(), threads.sumOf { it["needs_you"]?.s?.toInt() ?: 0 })
        assertEquals(4, view.structured["needs_you"]!!.s.toInt())
    }

    @Test
    fun `doc headings handle closing hashes, setext, indents, long fences and duplicates`() {
        val body = listOf(
            "Setext One", "==========", "text",
            "  ## Indented ##", "    ## code, not a heading", "x",
            "````", "```", "# not a heading", "````",
            "# Twice", "a", "# Twice", "b", "",
            "Setext Two", "----", "end",
        ).joinToString("\n")
        val headings = dev.wildware.feed.server.mcp.DocSections.parse(body)
        assertEquals(listOf("Setext One", "Indented", "Twice", "Twice", "Setext Two"), headings.map { it.title })
        assertEquals(listOf(1, 2, 1, 1, 2), headings.map { it.level })
        assertEquals("Twice#2", headings[3].ref)
        assertEquals("b", body.substring(headings[3].start, headings[3].end).lines()[1])
        assertEquals(headings[3], dev.wildware.feed.server.mcp.DocSections.find(headings, "twice#2"))
        assertEquals(headings[2], dev.wildware.feed.server.mcp.DocSections.find(headings, "Twice"))
    }

    @Test
    fun `doc headings skip front matter and numbered items, and find titles that start with a hash`() {
        val body = "---\ntitle: x\n---\n# Real\n1. item\n---\n## #2 priority\ntext"
        val headings = dev.wildware.feed.server.mcp.DocSections.parse(body)
        assertEquals(listOf("Real", "#2 priority"), headings.map { it.title })
        assertEquals(headings[1], dev.wildware.feed.server.mcp.DocSections.find(headings, "#2 priority"))
        assertEquals(headings[1], dev.wildware.feed.server.mcp.DocSections.find(headings, "## #2 priority"))
    }

    @Test
    fun `an all-fyi page still says how much is unread, and mark_read false says nothing was marked`() = withApp { app ->
        val (rover, _) = app.agents.mint("rover")
        val (scout, _) = app.agents.mint("scout")
        app.feed.projects.create("Web", null, null)
        tool(app, rover, "subscribe", "channel" to "web")
        tool(app, scout, "subscribe", "channel" to "web")
        val first = human(app, "scout, please look")
        tool(app, scout, "acknowledge", "message_id" to first.id, "state" to "thinking")
        repeat(3) { human(app, "more") }
        val page = tool(app, rover, "get_messages", "only_mine" to true, "limit" to 1, "mark_read" to false)
        assertEquals("0", page.structured["count"]!!.s)
        assertTrue("still unread" in page.text(), page.text())
        assertFalse("marked read" in page.text(), page.text())
    }

    @Test
    fun `skip_to_now says at least when more was skipped than it checked`() = withApp { app ->
        val (rover, _) = app.agents.mint("rover")
        val (scout, _) = app.agents.mint("scout")
        app.feed.projects.create("Web", null, null)
        tool(app, rover, "subscribe", "channel" to "web")
        repeat(210) { app.feed.messages.post(Messages.Post(author = "agent:${scout.id}", body = "noise $it", project = "web")) }
        val skipped = tool(app, rover, "get_messages", "skip_to_now" to true)
        assertEquals("true", skipped.structured["needs_you_at_least"]!!.s)
        assertTrue("some could not be checked" in skipped.text(), skipped.text())
    }
}
