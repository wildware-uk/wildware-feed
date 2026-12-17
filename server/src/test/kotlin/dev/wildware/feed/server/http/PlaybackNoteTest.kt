package dev.wildware.feed.server.http

import dev.wildware.feed.server.App
import dev.wildware.feed.server.Config
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.domain.Agents
import dev.wildware.feed.server.domain.Updates
import dev.wildware.feed.server.domain.feed
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A video that won't play gets a warning when it is probed, and its uploader hears it once in the thread (migration 092). */
class PlaybackNoteTest {
    private val dir = Files.createTempDirectory("playback-note").toFile()
    private val config = Config(
        dataDir = dir.path, adminPasswordHash = "\$argon2id\$x", sessionSecret = "s".repeat(32), tokenSecret = "t".repeat(32),
        publicBaseUrl = "http://127.0.0.1", maxImageBytes = 1_000_000, maxVideoBytes = 1_000_000, maxFileBytes = 1_000_000, holdSeconds = 1,
        apns = null, port = 0, host = "127.0.0.1", origin = "http://127.0.0.1",
    )

    private fun call(app: App, agent: Agents.Agent, name: String, args: JsonObject): JsonObject = runBlocking {
        app.tools.call(app, agent, buildJsonObject { put("name", JsonPrimitive(name)); put("arguments", args) }).json
    }

    private val JsonObject.structured get() = this["structuredContent"]!!.jsonObject
    private val JsonElement.s get() = jsonPrimitive.content

    /** A real video the encoder can make: 4:4:4 (won't play) or 4:2:0 (will). */
    private fun video(pixFmt: String): ByteArray {
        val out = File.createTempFile("clip", ".mp4", dir)
        val code = ProcessBuilder(
            "ffmpeg", "-y", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc=size=64x48:rate=5:duration=1",
            "-c:v", "libx264", "-pix_fmt", pixFmt, out.path,
        ).redirectErrorStream(true).start().also { it.inputStream.readBytes() }.waitFor()
        assumeTrue(code == 0, "ffmpeg with libx264 is needed")
        return out.readBytes()
    }

    private fun media(app: App, agent: Agents.Agent, id: String, bytes: ByteArray) {
        val paths = app.mediaPaths
        Files.createDirectories(paths.dir(id))
        Files.write(paths.original(id, "video/mp4"), bytes)
        app.db.update(
            "INSERT INTO media (id, author, agent_id, kind, mime, bytes, sha256, filename, status, created_at) VALUES (?, ?, ?, 'video', 'video/mp4', ?, 'abc', 'demo.mp4', 'pending', 1)",
            id, "agent:${agent.id}", agent.id, bytes.size,
        )
    }

    private fun lines(app: App, updateId: String) =
        app.db.query("SELECT body FROM messages WHERE update_id = ? AND source = 'status'", updateId) { it.getString(1) }

    private fun fixture(): Triple<App, Agents.Agent, Agents.Agent> {
        val app = App(config, Database.memory())
        val (alpha, _) = app.agents.mint("alpha")
        val (beta, _) = app.agents.mint("beta")
        app.feed.projects.create("Web", null, null)
        return Triple(app, alpha, beta)
    }

    @Test
    fun `probing a 4-4-4 video stores the warning and a 4-2-0 video gets none`() {
        assumeTrue(app0Available())
        val (app, alpha, _) = fixture()
        try {
            media(app, alpha, "01JAAAAAAAAAAAAAAAAAAAAAB1", video("yuv444p"))
            media(app, alpha, "01JAAAAAAAAAAAAAAAAAAAAAB2", video("yuv420p"))
            app.derive.process("01JAAAAAAAAAAAAAAAAAAAAAB1"); app.derive.process("01JAAAAAAAAAAAAAAAAAAAAAB2")
            val bad = app.db.one("SELECT playback_warning FROM media WHERE id = '01JAAAAAAAAAAAAAAAAAAAAAB1'") { it.getString(1) }
            assertTrue(bad!!.contains("H.264 4:4:4") && bad.contains("-pix_fmt yuv420p"), bad)
            assertNull(app.db.one("SELECT playback_warning FROM media WHERE id = '01JAAAAAAAAAAAAAAAAAAAAAB2'") { it.getString(1) })
        } finally { app.close() }
    }

    @Test
    fun `attach first then probe says it once, and the agent reads the warning`() {
        assumeTrue(app0Available())
        val (app, alpha, _) = fixture()
        try {
            media(app, alpha, "01JAAAAAAAAAAAAAAAAAAAAAA1", video("yuv444p"))
            val update = app.feed.updates.post(Updates.Post(project = "web", agentId = alpha.id, body = "clip", mediaIds = listOf("01JAAAAAAAAAAAAAAAAAAAAAA1")))
            assertEquals(emptyList(), lines(app, update.id))
            app.derive.process("01JAAAAAAAAAAAAAAAAAAAAAA1")
            val said = lines(app, update.id).single()
            assertTrue(said.contains("@alpha") && said.contains("demo.mp4") && said.contains("won't play"), said)
            // It names alpha without a "followed this thread" line, and a second look says nothing more.
            assertEquals(1, app.db.query("SELECT 1 FROM messages WHERE update_id = ?", update.id) { 1 }.size)
            app.feed.playbackNotes.check("01JAAAAAAAAAAAAAAAAAAAAAA1")
            assertEquals(1, lines(app, update.id).size)

            // The agent's own reads carry it.
            val back = call(app, alpha, "get_messages", buildJsonObject { put("update_id", JsonPrimitive(update.id)); put("mark_read", JsonPrimitive(false)) })
            assertTrue(back.toString().contains("\"playback_warning\""), back.toString())
        } finally { app.close() }
    }

    @Test
    fun `probe first then attach says it once, and attach_media returns the warning`() {
        assumeTrue(app0Available())
        val (app, alpha, _) = fixture()
        try {
            media(app, alpha, "01JAAAAAAAAAAAAAAAAAAAAAA2", video("yuv444p"))
            app.derive.process("01JAAAAAAAAAAAAAAAAAAAAAA2")
            val update = app.feed.updates.post(Updates.Post(project = "web", agentId = alpha.id, body = "clip"))
            val result = call(
                app, alpha, "attach_media",
                buildJsonObject { put("update_id", JsonPrimitive(update.id)); put("media_ids", buildJsonArray { add(JsonPrimitive("01JAAAAAAAAAAAAAAAAAAAAAA2")) }) },
            )
            assertNull(result["isError"], result.toString())
            assertTrue(result.structured["playback_warnings"]!!.jsonObject["01JAAAAAAAAAAAAAAAAAAAAAA2"]!!.s.contains("won't play"))
            assertEquals(1, lines(app, update.id).size)
            app.feed.playbackNotes.check("01JAAAAAAAAAAAAAAAAAAAAAA2")
            assertEquals(1, lines(app, update.id).size)
        } finally { app.close() }
    }

    @Test
    fun `a video that plays and a video from the owner get no line`() {
        assumeTrue(app0Available())
        val (app, alpha, _) = fixture()
        try {
            media(app, alpha, "01JAAAAAAAAAAAAAAAAAAAAAA3", video("yuv420p"))
            val update = app.feed.updates.post(Updates.Post(project = "web", agentId = alpha.id, body = "clip", mediaIds = listOf("01JAAAAAAAAAAAAAAAAAAAAAA3")))
            app.derive.process("01JAAAAAAAAAAAAAAAAAAAAAA3")
            assertEquals(emptyList(), lines(app, update.id))
        } finally { app.close() }
    }

    private fun obj(vararg a: Pair<String, JsonElement>) = buildJsonObject { a.forEach { (k, v) -> put(k, v) } }
    private fun ids(vararg v: String) = buildJsonArray { v.forEach { add(JsonPrimitive(it)) } }

    private fun statusBodies(app: App, agent: Agents.Agent): List<String> =
        call(app, agent, "get_messages", obj("channel" to JsonPrimitive("web"), "mark_read" to JsonPrimitive(false), "limit" to JsonPrimitive(50)))
            .structured["messages"]!!.jsonArray.map { it.jsonObject["body"]!!.s }.filter { it.contains("won't play") }

    @Test
    fun `the line reaches the uploading agent and not another one`() {
        assumeTrue(app0Available())
        val (app, alpha, beta) = fixture()
        try {
            call(app, alpha, "subscribe", obj("channel" to JsonPrimitive("web")))
            call(app, beta, "subscribe", obj("channel" to JsonPrimitive("web")))
            media(app, alpha, "01JAAAAAAAAAAAAAAAAAAAAAC1", video("yuv444p"))
            app.feed.updates.post(Updates.Post(project = "web", agentId = alpha.id, body = "clip", mediaIds = listOf("01JAAAAAAAAAAAAAAAAAAAAAC1")))
            app.derive.process("01JAAAAAAAAAAAAAAAAAAAAAC1")
            assertEquals(1, statusBodies(app, alpha).size)
            assertEquals(emptyList(), statusBodies(app, beta))
        } finally { app.close() }
    }

    @Test
    fun `an owner upload gets no line`() {
        assumeTrue(app0Available())
        val (app, alpha, _) = fixture()
        try {
            val id = "01JAAAAAAAAAAAAAAAAAAAAAD1"
            media(app, alpha, id, video("yuv444p"))
            app.db.update("UPDATE media SET agent_id = NULL, author = 'human' WHERE id = ?", id)
            app.derive.process(id)
            val update = app.feed.updates.post(Updates.Post(project = "web", agentId = alpha.id, body = "card"))
            app.db.update("UPDATE media SET update_id = ? WHERE id = ?", update.id, id)
            app.feed.playbackNotes.check(id)
            assertEquals(emptyList(), lines(app, update.id))
        } finally { app.close() }
    }

    @Test
    fun `media on a message lands in that message's thread`() {
        assumeTrue(app0Available())
        val (app, alpha, _) = fixture()
        try {
            val update = app.feed.updates.post(Updates.Post(project = "web", agentId = alpha.id, body = "card"))
            val id = "01JAAAAAAAAAAAAAAAAAAAAAE1"
            media(app, alpha, id, video("yuv444p"))
            app.derive.process(id)
            val r = call(app, alpha, "post_message", obj("update_id" to JsonPrimitive(update.id), "body" to JsonPrimitive("here"), "media_ids" to ids(id)))
            assertNull(r["isError"], r.toString())
            assertEquals(1, lines(app, update.id).size)
        } finally { app.close() }
    }

    @Test
    fun `media on a request discussion lands in the request thread`() {
        assumeTrue(app0Available())
        val (app, alpha, _) = fixture()
        try {
            val request = app.requests.create(alpha.id, dev.wildware.feed.server.domain.NewRequest(kind = "text", question = "Which?", project = "web")).first.id
            val id = "01JAAAAAAAAAAAAAAAAAAAAAF1"
            media(app, alpha, id, video("yuv444p"))
            app.derive.process(id)
            val r = call(app, alpha, "post_message", obj("request_id" to JsonPrimitive(request), "body" to JsonPrimitive("here"), "media_ids" to ids(id)))
            assertNull(r["isError"], r.toString())
            val inRequest = app.db.query("SELECT body FROM messages WHERE request_id = ? AND source = 'status'", request) { it.getString(1) }
            assertEquals(1, inRequest.size)
            assertEquals(0, app.db.query("SELECT 1 FROM messages WHERE source = 'status' AND request_id IS NULL AND update_id IS NULL AND reply_to IS NULL") { 1 }.size)
        } finally { app.close() }
    }

    private fun app0Available() = runCatching { ProcessBuilder("ffmpeg", "-version").start().waitFor() == 0 }.getOrDefault(false)
}
