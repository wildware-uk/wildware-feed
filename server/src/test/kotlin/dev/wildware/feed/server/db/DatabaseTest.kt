package dev.wildware.feed.server.db

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DatabaseTest {
    @Test
    fun `the migrations are the TS server's, byte for byte, then this server's own`() {
        // 1 to 47 are the TS server's; 48 is media retention, 49 a question's priority, 50 agent pairing, 51 OAuth,
        // 52 subscriptions, 53 channels and projects, 54 secrets, 55 people, 56 card refs, 57 blocks, 58 teams apart, 59 many teams,
        // 60 the owner adds and removes agents, 61 send keys, 62 one-time codes know their email, 63 a repeat send is found fast,
        // 64 a team takes over home, 65 a message knows it was spoken, 66 a secret shared in a thread, 67 feedback,
        // 68 per channel and per project permissions, 69 channels and projects keep their order,
        // 70 the board, 71 people delete their own account, 72 row security covers later tables, 73 a removed person's agents are revoked, 74 work is assigned, 75 teams have a plan, 76 channels keep docs, 77 members describe themselves, 78 videos get a playback copy, 79 teams say who bills them, 80 pull requests on cards, 81 quick replies on messages, 82 deletes wipe what they delete, 83 agents share their own secrets, 84 a live status on a thread, 85 large uploads straight to the bucket, 86 member groups, 87 voice-note transcript fixes, 88 media in docs, 89 work details, 90 cards page by their last activity, 91 teammates, 92 videos that will not play get a warning, 93 priority on work, 94 shared skills.
        assertEquals((1..94).toList(), Migrations.all.map { it.version })
        for (m in Migrations.all) assertEquals(m.checksum, Migrations.checksum(m.sql), "migration ${m.version}")
        assertEquals(listOf(16, 25, 26, 31, 34, 38), Migrations.all.filter { it.rebuildsTables }.map { it.version })
    }

    @Test
    fun `a fresh database at migration 47 has exactly the TS server's schema`() {
        val expected = Json.parseToJsonElement(javaClass.getResource("/ts-schema.json")!!.readText()).let { root ->
            (root as kotlinx.serialization.json.JsonArray).map {
                val o = it.jsonObject
                listOf("type", "name", "table", "sql").map { k -> o[k]?.jsonPrimitive?.content }
            }
        }
        Database.sqliteMemory(upTo = 47).use { db ->
            val actual = db.query(
                "SELECT type, name, tbl_name, sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type, name",
            ) { listOf(it.getString(1), it.getString(2), it.getString(3), it.getString(4)) }
            assertEquals(expected.size, actual.size)
            for ((want, got) in expected.zip(actual)) assertEquals(want, got)
        }
    }

    @Test
    fun `opening again applies nothing, and a changed or unknown migration refuses to start`() {
        val dir = Files.createTempDirectory("feed-db").toFile()
        try {
            Database.open(dir.path).use { db ->
                assertEquals(Migrations.all.size, db.one("SELECT count(*) FROM schema_migrations") { it.getInt(1) })
            }
            Database.open(dir.path).use { db ->
                assertEquals(Migrations.all.size, db.one("SELECT count(*) FROM schema_migrations") { it.getInt(1) })
                assertEquals("wal", db.one("PRAGMA journal_mode") { it.getString(1) })
                db.update("UPDATE schema_migrations SET checksum = 'x' WHERE version = 3")
            }
            val changed = assertFailsWith<IllegalStateException> { Database.open(dir.path) }
            assertTrue(changed.message!!.startsWith("Migrations are append-only"))

            Database.open(dir.path, migrate = false).use { db ->
                db.update("UPDATE schema_migrations SET checksum = ? WHERE version = 3", Migrations.all[2].checksum)
                db.update("INSERT INTO schema_migrations VALUES (99, 'future', 'x', 0)")
            }
            val newer = assertFailsWith<IllegalStateException> { Database.open(dir.path) }
            assertTrue(newer.message!!.startsWith("Refusing to run against a newer database"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
