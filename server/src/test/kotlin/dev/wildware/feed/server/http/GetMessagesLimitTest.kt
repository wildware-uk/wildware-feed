package dev.wildware.feed.server.http

import dev.wildware.feed.server.App
import dev.wildware.feed.server.Config
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.domain.Agents
import dev.wildware.feed.server.domain.Messages
import dev.wildware.feed.server.domain.feed
import dev.wildware.feed.server.mcp.Attachments
import dev.wildware.feed.server.media.Chunks
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * get_messages hands over a few lines at a time (10 unless told, at most 50), and leaves pictures
 * out of the reply unless the agent asks for them: each read used to carry 50 lines and their pictures.
 */
class GetMessagesLimitTest {
    private val dir = Files.createTempDirectory("get-messages-limit").toFile()
    private val config = Config(
        dataDir = dir.path, adminPasswordHash = "\$argon2id\$x", sessionSecret = "s".repeat(32), tokenSecret = "t".repeat(32),
        publicBaseUrl = "http://127.0.0.1", maxImageBytes = 1_000_000, maxVideoBytes = 1_000_000, maxFileBytes = 1_000_000, holdSeconds = 1,
        apns = null, port = 0, host = "127.0.0.1", origin = "http://127.0.0.1",
    )

    private fun call(app: App, agent: Agents.Agent, name: String, vararg args: Pair<String, Any>): JsonObject = runBlocking {
        val arguments = buildJsonObject {
            for ((k, v) in args) put(k, when (v) { is Boolean -> JsonPrimitive(v); is Int -> JsonPrimitive(v); else -> JsonPrimitive(v.toString()) })
        }
        app.tools.call(app, agent, buildJsonObject { put("name", JsonPrimitive(name)); put("arguments", arguments) }).json
    }

    private fun tool(app: App, agent: Agents.Agent, name: String, vararg args: Pair<String, Any>): JsonObject {
        val result = call(app, agent, name, *args)
        assertNull(result["isError"], "$name failed: $result")
        return result
    }

    private val JsonObject.structured get() = this["structuredContent"]!!.jsonObject
    private val JsonElement.s get() = jsonPrimitive.content
    private fun JsonObject.bodies() = structured["messages"]!!.jsonArray.map { it.jsonObject["body"]!!.s }
    private fun JsonObject.imageBlocks() = this["content"]!!.jsonArray.filter { it.jsonObject["type"]?.s == "image" }

    private fun png(): ByteArray {
        val image = BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until 40) for (y in 0 until 30) image.setRGB(x, y, (x * 6 shl 16) or (y * 8 shl 8))
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    private fun upload(app: App, name: String, mime: String, bytes: ByteArray): String = runBlocking {
        var sent = false
        app.uploads.ownerUpload(name, mime, Chunks { if (sent) null else bytes.also { sent = true } }, bytes.size.toLong()).id
    }

    @Test
    fun `a read hands over ten lines unless told, and limit picks another number`() {
        val app = App(config, Database.memory())
        val (alpha, _) = app.agents.mint("alpha")
        app.feed.projects.create("Web", null, null)
        tool(app, alpha, "subscribe", "channel" to "web")
        repeat(14) { app.feed.messages.post(Messages.Post(author = Messages.HUMAN, body = "line $it", project = "web")) }

        // A peek with limit 3 gives the first three and leaves all fourteen unread.
        val peek = tool(app, alpha, "get_messages", "channel" to "web", "limit" to 3, "mark_read" to false)
        assertEquals((0 until 3).map { "line $it" }, peek.bodies())
        assertEquals(3, peek.structured["count"]!!.s.toInt())
        assertEquals(14, peek.structured["unread"]!!.s.toInt())

        // No limit: ten, and the cursor moves only past those ten.
        val first = tool(app, alpha, "get_messages")
        assertEquals((0 until 10).map { "line $it" }, first.bodies())
        assertEquals(4, first.structured["unread"]!!.s.toInt())
        assertTrue(first["content"]!!.jsonArray[0].jsonObject["text"]!!.s.startsWith("10 new messages, oldest first. 4 still unread; call again for the rest."))
        assertEquals((10 until 14).map { "line $it" }, tool(app, alpha, "get_messages").bodies())

        // A cursor read honours it too.
        val since = first.structured["cursor"]!!.s
        assertEquals(listOf("line 10", "line 11"), tool(app, alpha, "get_messages", "since" to since, "limit" to 2).bodies())

        // At most fifty, at least one.
        assertEquals("true", call(app, alpha, "get_messages", "limit" to 0)["isError"]?.s)
        assertEquals("true", call(app, alpha, "get_messages", "limit" to 51)["isError"]?.s)
    }

    @Test
    fun `pictures stay out of the reply unless include_images is true`() {
        val app = App(config, Database.memory())
        try {
            val (alpha, _) = app.agents.mint("alpha")
            app.feed.projects.create("Web", null, null)
            tool(app, alpha, "subscribe", "channel" to "web")
            val picture = upload(app, "chart.png", "image/png", png())
            val notes = upload(app, "notes.txt", "text/plain", "the notes".toByteArray())
            val post = app.feed.messages.post(Messages.Post(author = Messages.HUMAN, body = "see these", project = "web", mediaIds = listOf(picture, notes)))

            // By default: no picture data, but the picture is listed with its link; text files still come along.
            val plain = tool(app, alpha, "get_messages", "mark_read" to false)
            assertEquals(emptyList(), plain.imageBlocks())
            val listed = plain.structured["messages"]!!.jsonArray.single().jsonObject["attachments"]!!.jsonArray.map { it.jsonObject }
            val pic = listed.single { it["media_id"]!!.s == picture }
            assertEquals("false", pic["included"]!!.s)
            assertEquals(Attachments.IMAGES_LEFT_OUT, pic["reason"]!!.s)
            assertEquals("http://127.0.0.1/api/agent/media/$picture", pic["download_url"]!!.s)
            assertEquals("true", listed.single { it["media_id"]!!.s == notes }["included"]!!.s)
            assertTrue(plain.toString().contains("the notes"))

            // Asked for: the picture rides inline, on a channel read and on a whole-thread read.
            assertEquals(1, tool(app, alpha, "get_messages", "mark_read" to false, "include_images" to true).imageBlocks().size)
            assertEquals(emptyList(), tool(app, alpha, "get_messages", "message_id" to post.id).imageBlocks())
            assertEquals(1, tool(app, alpha, "get_messages", "message_id" to post.id, "include_images" to true).imageBlocks().size)
        } finally {
            app.close()
        }
    }
}
