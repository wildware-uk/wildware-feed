package dev.wildware.feed.server.http

import dev.wildware.feed.server.App
import dev.wildware.feed.server.Config
import dev.wildware.feed.server.auth.Passwords
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.db.Migrations
import dev.wildware.feed.server.domain.Agents
import dev.wildware.feed.server.domain.CardRef
import dev.wildware.feed.server.domain.DomainError
import dev.wildware.feed.server.domain.Messages
import dev.wildware.feed.server.domain.Updates
import dev.wildware.feed.server.domain.docs
import dev.wildware.feed.server.domain.feed
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** Deleting really deletes (docs/DELETES.md): nothing reads it back, and the database keeps only a tombstone. */
class HardDeleteTest {
    private fun config() = Config(
        dataDir = "unused", adminPasswordHash = Passwords.hash("owner password"), sessionSecret = "s".repeat(32), tokenSecret = "t".repeat(32),
        publicBaseUrl = "http://127.0.0.1", maxImageBytes = 1_000_000, maxVideoBytes = 1_000_000, maxFileBytes = 1_000_000, holdSeconds = 1,
        apns = null, port = 0, host = "127.0.0.1", origin = "http://127.0.0.1",
    )

    private fun tool(app: App, agent: Agents.Agent, name: String, vararg args: Pair<String, String>): JsonObject = runBlocking {
        val arguments = buildJsonObject { for ((k, v) in args) put(k, JsonPrimitive(v)) }
        app.tools.call(app, agent, buildJsonObject { put("name", JsonPrimitive(name)); put("arguments", arguments) }).json
    }

    private fun JsonObject.error(): String? = this["structuredContent"]?.jsonObject?.get("error")?.jsonPrimitive?.content

    private fun count(app: App, sql: String, vararg args: Any?): Long = app.db.one(sql, *args) { it.getLong(1) } ?: 0

    @Test
    fun `a comment's id does not read back the deleted update it was on`() = App(config(), Database.memory()).use { app ->
        // The leak the owner hit: get_messages by a comment's id handed back the deleted update's words.
        val (alpha, _) = app.agents.mint("alpha")
        app.feed.projects.create("Web", null, null)
        val update = app.feed.updates.post(Updates.Post(project = "web", agentId = alpha.id, title = "Launch plan", body = "the launch code is 4471"))
        val comment = app.feed.messages.post(Messages.Post(author = Messages.HUMAN, body = "and the backup code is 9902", updateId = update.id))
        app.feed.updates.delete(update.id)

        for (asked in listOf(tool(app, alpha, "get_messages", "message_id" to comment.id), tool(app, alpha, "get_messages", "update_id" to update.id))) {
            val text = asked.toString()
            assertEquals("not_found", asked.error(), text)
            assertFalse(text.contains("4471") || text.contains("9902") || text.contains("Launch plan"), text)
        }
        val unread = tool(app, alpha, "get_messages").toString()
        assertFalse(unread.contains("9902"), "its comments went with it: $unread")
        assertEquals("", app.db.one("SELECT body FROM updates WHERE team_id = :team AND id = ?", update.id) { it.getString(1) })
        assertEquals(null, app.db.one("SELECT title FROM updates WHERE team_id = :team AND id = ?", update.id) { it.getString(1) })
        assertEquals("", app.db.one("SELECT body FROM messages WHERE team_id = :team AND id = ?", comment.id) { it.getString(1) })
    }

    @Test
    fun `an unsent message keeps only its tombstone`() = App(config(), Database.memory()).use { app ->
        val (alpha, _) = app.agents.mint("alpha")
        app.feed.projects.create("Web", null, null)
        val post = app.feed.messages.post(Messages.Post(author = "agent:${alpha.id}", body = "the password is hunter2 @alpha", project = "web"))
        val reply = app.feed.messages.post(Messages.Post(author = Messages.HUMAN, body = "and the pin is 5531", replyTo = post.id))
        val card = CardRef("message", post.id)
        app.feed.cards.react(card, Messages.HUMAN, "👍", true)
        tool(app, alpha, "acknowledge", "message_id" to post.id, "state" to "done")
        tool(app, alpha, "set_card_field", "message_id" to post.id, "name" to "token", "value" to "abc-secret")
        app.feed.messages.delete(post.id, Messages.HUMAN)

        for (id in listOf(post.id, reply.id)) {
            assertEquals("", app.db.one("SELECT body FROM messages WHERE team_id = :team AND id = ?", id) { it.getString(1) })
            assertEquals(1L, count(app, "SELECT count(*) FROM messages WHERE team_id = :team AND id = ? AND deleted_at IS NOT NULL", id), "the tombstone stays")
            for (table in listOf("reactions", "acknowledgements", "card_fields", "message_mentions", "message_deliveries", "notifications")) {
                assertEquals(0L, count(app, "SELECT count(*) FROM $table WHERE team_id = :team AND message_id = ?", id), table)
            }
            val asked = tool(app, alpha, "get_messages", "message_id" to id)
            assertEquals("not_found", asked.error(), asked.toString())
        }
        val again = tool(app, alpha, "delete_message", "message_id" to post.id).toString()
        assertFalse(again.contains("hunter2"), again)
    }

    @Test
    fun `a deleted doc takes its title, text and history with it`() = App(config(), Database.memory()).use { app ->
        val (alpha, _) = app.agents.mint("alpha")
        app.feed.projects.create("Web", null, null)
        val doc = app.feed.docs.create("web", "Secret plan", "version one: 1111", "human")
        app.feed.docs.save(doc.id, doc.version, null, "version two: 2222", "human")
        app.feed.docs.delete(doc.id, "human")

        assertEquals(0L, count(app, "SELECT count(*) FROM doc_versions WHERE team_id = :team AND doc_id = ?", doc.id))
        assertEquals("" to "", app.db.one("SELECT title, body FROM docs WHERE team_id = :team AND id = ?", doc.id) { it.getString(1) to it.getString(2) })
        assertFailsWith<DomainError> { app.feed.docs.version(doc.id, 1) }
        val read = tool(app, alpha, "read_doc", "doc_id" to doc.id)
        assertEquals("not_found", read.error(), read.toString())
        val found = tool(app, alpha, "search_docs", "query" to "2222").toString()
        assertFalse(found.contains(doc.id), found)
    }

    @Test
    fun `migration 082 scrubs what was deleted before`() = Database.sqliteMemory(upTo = 81).use { db ->
        val at = 1_800_000_000_000L
        db.update("INSERT INTO projects (team_id, id, slug, name, created_at, updated_at) VALUES ('home', 'p1', 'web', 'Web', ?, ?)", at, at)
        db.update("INSERT INTO agents (team_id, id, name, token_hash, created_at) VALUES ('home', 'a1', 'alpha', 'h', ?)", at)
        db.update(
            "INSERT INTO updates (team_id, id, project_id, agent_id, title, body, level, pinned, created_at, priority, deleted_at) " +
                "VALUES ('home', 'u1', 'p1', 'a1', 'Old plan', 'old words', 'info', 0, ?, 'normal', ?)", at, at,
        )
        db.update("INSERT INTO messages (team_id, id, project_id, update_id, author, body, created_at, pinned) VALUES ('home', 'c1', 'p1', 'u1', 'human', 'a comment', ?, 0)", at)
        db.update("INSERT INTO messages (team_id, id, project_id, author, body, created_at, pinned, deleted_at) VALUES ('home', 'm1', 'p1', 'human', 'unsent words', ?, 0, ?)", at, at)
        db.update("INSERT INTO reactions (team_id, id, message_id, actor, emoji, created_at) VALUES ('home', 'r1', 'm1', 'human', 'x', ?)", at)
        db.update(
            "INSERT INTO docs (team_id, id, project_id, title, title_key, body, version, created_by, created_at, updated_by, updated_at, deleted_at) " +
                "VALUES ('home', 'd1', 'p1', 'Gone', 'deleted:d1', 'doc words', 2, 'human', ?, 'human', ?, ?)", at, at, at,
        )
        db.update("INSERT INTO doc_versions (team_id, id, doc_id, version, title, body, saved_by, saved_at) VALUES ('home', 'v1', 'd1', 1, 'Gone', 'older words', 'human', ?)", at)

        Migrations.run(db)

        fun text(sql: String) = db.one(sql) { it.getString(1) }
        assertEquals("", text("SELECT body FROM updates WHERE id = 'u1'"))
        assertEquals(null, text("SELECT title FROM updates WHERE id = 'u1'"))
        assertEquals("", text("SELECT body FROM messages WHERE id = 'm1'"))
        assertEquals("", text("SELECT body FROM messages WHERE id = 'c1'"), "a deleted update's comment goes with it")
        assertEquals(at.toString(), text("SELECT deleted_at FROM messages WHERE id = 'c1'"))
        assertEquals("", text("SELECT body FROM docs WHERE id = 'd1'"))
        assertEquals("0", text("SELECT count(*) FROM doc_versions"))
        assertEquals("0", text("SELECT count(*) FROM reactions"))
    }
}
