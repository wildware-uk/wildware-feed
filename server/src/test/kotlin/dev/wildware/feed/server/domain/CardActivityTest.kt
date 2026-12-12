package dev.wildware.feed.server.domain

import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.db.Dialect
import dev.wildware.feed.server.db.Migrations
import dev.wildware.feed.server.db.PostgresMigrations
import dev.wildware.feed.server.db.SqlScript
import dev.wildware.feed.server.events.Bus
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Update cards page by their last activity (migration 090), so a busy old card comes back to the top. */
class CardActivityTest {
    private var now = 1_763_474_000_000L
    private val db = Database.memory()
    private val feed = Feed(db, Bus { now }) { now }
    private val reads = Reads(db) { now }

    @AfterTest fun close() = db.close()

    private fun setup() {
        db.update("INSERT INTO agents (id, name, token_hash, created_at) VALUES ('A1', 'scout', 'hash-A1', 1)")
        feed.projects.create("P", null, null)
        feed.projects.create("Q", null, null)
    }

    /** Posts [count] cards a second apart, oldest first, and answers their ids in that order. */
    private fun cards(count: Int, project: String = "p"): List<String> = (1..count).map {
        now += 1000
        feed.updates.post(Updates.Post(project = project, agentId = "A1", body = "card $it")).id
    }

    private fun reply(updateId: String, followLine: Boolean = false): MessageRow {
        now += 1000
        return feed.messages.post(Messages.Post(author = "agent:A1", body = "progress", updateId = updateId, followLine = followLine))
    }

    private fun activity(id: String) = db.one("SELECT activity_at FROM updates WHERE id = ?", id) { it.getLong(1) }

    @Test
    fun `a new card starts at its own time`() {
        setup()
        val (card) = cards(1)
        assertEquals(now, activity(card))
    }

    @Test
    fun `a reply on an old card brings it back on the first page`() {
        setup()
        val ids = cards(5)
        assertEquals(ids.reversed().take(2), reads.updatesPage(null, 2, null).ids)
        reply(ids[0])
        assertEquals(listOf(ids[0], ids[4]), reads.updatesPage(null, 2, null).ids)
        assertEquals(now, activity(ids[0]))
        // A channel's own feed too.
        assertEquals(ids[0], reads.updatesPage("p", 1, null).ids.single())
    }

    @Test
    fun `a work change lifts a card`() {
        setup()
        val ids = cards(3)
        now += 1000
        feed.cards.setStatus(CardRef("update", ids[0]), "in_progress")
        assertEquals(ids[0], reads.updatesPage(null, 1, null).ids.single())
        assertEquals(now, activity(ids[0]))
    }

    @Test
    fun `a follow line does not lift a card`() {
        setup()
        val ids = cards(3)
        val before = activity(ids[0])
        reply(ids[0], followLine = true)
        assertEquals(before, activity(ids[0]))
        assertEquals(ids[2], reads.updatesPage(null, 1, null).ids.single())
    }

    @Test
    fun `an unsent reply no longer counts`() {
        setup()
        val ids = cards(2)
        val created = activity(ids[0])
        val line = reply(ids[0])
        assertEquals(ids[0], reads.updatesPage(null, 1, null).ids.single())
        feed.messages.delete(line.id, "agent:A1")
        assertEquals(created, activity(ids[0]))
        assertEquals(ids[1], reads.updatesPage(null, 1, null).ids.single())
    }

    @Test
    fun `paging by activity has no repeats or gaps when activity ties`() {
        setup()
        // Seven cards that all last moved at the same moment, and three that didn't.
        val ids = cards(10)
        val tie = now + 5000
        db.update("UPDATE updates SET activity_at = ? WHERE id IN (${ids.take(7).joinToString { "?" }})", tie, *ids.take(7).toTypedArray())
        val seen = mutableListOf<String>()
        var cursor: String? = null
        do {
            val page = reads.updatesPage(null, 3, cursor)
            seen += page.ids
            cursor = page.json["nextCursor"]!!.takeIf { it != JsonNull }?.jsonPrimitive?.content
        } while (cursor != null)
        assertEquals(ids.take(7).reversed() + ids.drop(7).reversed(), seen)
    }

    @Test
    fun `a channel pages past its first page in activity order`() {
        setup()
        val ids = cards(5)
        cards(2, project = "q")
        reply(ids[0])
        reply(ids[2])
        val seen = mutableListOf<String>()
        var cursor: String? = null
        do {
            val page = reads.updatesPage("p", 2, cursor)
            seen += page.ids
            cursor = page.json["nextCursor"]!!.takeIf { it != JsonNull }?.jsonPrimitive?.content
        } while (cursor != null)
        assertEquals(listOf(ids[2], ids[0], ids[4], ids[3], ids[1]), seen)
    }

    @Test
    fun `a cursor from before activity paging still pages the old way`() {
        setup()
        val ids = cards(4)
        reply(ids[0])
        // The seq of the second-newest card posted: what an old page would have handed out.
        val seq = db.one("SELECT seq FROM updates WHERE id = ?", ids[2]) { it.getLong(1) }!!
        val page = reads.updatesPage(null, 1, seq.toString())
        assertEquals(listOf(ids[1]), page.ids)
        assertTrue(page.json["nextCursor"]!!.jsonPrimitive.content.all(Char::isDigit), "an old cursor goes on handing out old ones")
    }

    @Test
    fun `the migration works activity out from what is already there`() {
        setup()
        val ids = cards(4)
        reply(ids[0])
        val replied = now
        reply(ids[1], followLine = true)
        now += 1000
        feed.cards.setStatus(CardRef("update", ids[2]), "done")
        val moved = now
        val unsent = reply(ids[3])
        feed.messages.delete(unsent.id, "agent:A1")
        val created = ids.associateWith { id -> db.one("SELECT created_at FROM updates WHERE id = ?", id) { it.getLong(1) }!! }

        db.update("UPDATE updates SET activity_at = 0")
        // The set this database runs: SQLite's max(), or Postgres's GREATEST().
        val sql = if (db.dialect == Dialect.SQLITE) Migrations.all.single { it.version == 90 }.sql
        else PostgresMigrations.all.single { it.version == 90 }.sql
        SqlScript.split(sql)
            .filter { s -> s.lines().any { it.startsWith("UPDATE updates") } }
            .forEach { db.update(it) }

        assertEquals(replied, activity(ids[0]))
        assertEquals(created.getValue(ids[1]), activity(ids[1]), "a follow line is not activity")
        assertEquals(moved, activity(ids[2]))
        assertEquals(created.getValue(ids[3]), activity(ids[3]), "an unsent reply is not activity")
    }
}
