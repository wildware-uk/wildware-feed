package dev.wildware.feed.server.media

import dev.wildware.feed.server.App
import dev.wildware.feed.server.Config
import dev.wildware.feed.server.auth.Passwords
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.http.Wire
import dev.wildware.feed.server.http.feed
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Large files straight to the bucket in parts (migration 085, spec/07 §3c), against a real
 * S3-compatible server: the same throwaway one [S3ClientIntegrationTest] uses, and skipped without it.
 * Parts are S3's smallest (5 MiB) so the files stay small.
 */
@EnabledIfEnvironmentVariable(named = "S3_TEST_ENDPOINT", matches = ".+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MultipartUploadsTest {
    private val endpoint = System.getenv("S3_TEST_ENDPOINT").orEmpty()
    private val bucket = System.getenv("S3_TEST_BUCKET") ?: "feed-test"
    private val keyId = System.getenv("S3_TEST_ACCESS_KEY_ID").orEmpty()
    private val secret = System.getenv("S3_TEST_SECRET_ACCESS_KEY").orEmpty()
    private val s3 by lazy { S3Client(endpoint, bucket, keyId, secret, region = "auto") }
    private val part = MultipartUploads.S3_MIN_PART.toInt()
    private var now = System.currentTimeMillis()
    private val http = java.net.http.HttpClient.newHttpClient()

    @BeforeAll
    fun createBucket(): Unit = runBlocking {
        s3.send("PUT", "/$bucket").use {
            val body = String(it.body.readAllBytes())
            assertTrue(it.status == 200 || "BucketAlreadyOwnedByYou" in body || "BucketAlreadyExists" in body, "create bucket: ${it.status}")
        }
    }

    private fun config(dataDir: String, bucketed: Boolean = true) = Config(
        dataDir = dataDir, adminPasswordHash = Passwords.hash("owner password"), sessionSecret = "s".repeat(32), tokenSecret = "t".repeat(32),
        publicBaseUrl = "http://127.0.0.1", maxImageBytes = 1_000_000, maxVideoBytes = 1_000_000, maxFileBytes = 1_000_000, holdSeconds = 1,
        apns = null, port = 0, host = "127.0.0.1", origin = "http://127.0.0.1",
        s3 = if (bucketed) Config.S3(endpoint, bucket, keyId, secret, "auto") else null,
    )

    private fun withApp(bucketed: Boolean = true, block: suspend ApplicationTestBuilder.(App, HttpClient, String) -> Unit) {
        val dir = Files.createTempDirectory("multipart").toFile()
        val app = App(config(dir.path, bucketed), Database.memory()) { now }
        app.multipart.minPartSize = MultipartUploads.S3_MIN_PART
        try {
            testApplication {
                application { feed(app) }
                val (_, ownerKey) = app.devices.mint("Phone")
                block(app, createClient { followRedirects = false }, ownerKey)
            }
        } finally {
            app.close()
            dir.deleteRecursively()
        }
    }

    private suspend fun HttpClient.call(path: String, method: HttpMethod = HttpMethod.Get, key: String? = null, type: String? = null, body: ByteArray? = null): HttpResponse =
        request(path) {
            this.method = method
            if (path == "/mcp") header("Accept", "application/json, text/event-stream")
            if (key != null) header("Authorization", "Bearer $key")
            if (type != null) header("Content-Type", type)
            if (body != null) setBody(body)
        }

    private suspend fun HttpResponse.obj(): JsonObject = Wire.json.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.s(key: String) = this[key]!!.jsonPrimitive.content

    /** The path of an absolute upload url, for the test client. */
    private fun path(url: String) = URI(url).rawPath

    private suspend fun HttpClient.start(ownerKey: String, name: String, mime: String, bytes: Long): HttpResponse =
        call("/api/media/uploads", HttpMethod.Post, ownerKey, "application/json", """{"filename":"$name","mime":"$mime","bytes":$bytes}""".toByteArray())

    /** PUTs [bytes] to a presigned part link, as an app or curl would: no credentials of its own. */
    private fun putPart(url: String, bytes: ByteArray): Int =
        http.send(HttpRequest.newBuilder(URI(url)).PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(), BodyHandlers.discarding()).statusCode()

    private fun links(grant: JsonObject): Map<Int, String> =
        grant["parts"]!!.jsonArray.associate { it.jsonObject["part_number"]!!.jsonPrimitive.int to it.jsonObject.s("url") }

    private fun slice(file: ByteArray, n: Int, size: Int = part) = file.copyOfRange((n - 1) * size, minOf(n * size, file.size))

    private fun png(extra: Int): ByteArray {
        val image = BufferedImage(4, 3, BufferedImage.TYPE_INT_RGB)
        val head = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
        // Bytes after a PNG's end are ignored by readers, and make it big enough for two parts.
        return head + Random(7).nextBytes(extra)
    }

    private fun mediaRow(app: App, id: String) =
        app.db.one("SELECT bytes, sha256, status FROM media WHERE id = ?", id) { Triple(it.getLong(1), it.getString(2), it.getString(3)) }

    private fun limitStorage(app: App, bytes: Long?) {
        val changed = app.db.update("UPDATE teams SET storage_limit = ? WHERE id = 'home'", bytes)
        assertEquals(1, changed, "the home team has a row")
    }

    @Test
    fun `a file in two parts goes up and comes back whole`() = withApp { app, client, ownerKey ->
        val file = png(part + 1000)
        val started = client.start(ownerKey, "chart.png", "image/png", file.size.toLong())
        assertEquals(201, started.status.value, started.bodyAsText())
        val grant = started.obj()
        val mediaId = grant.s("media_id")
        assertEquals(2, grant["part_count"]!!.jsonPrimitive.int)
        assertEquals(part.toLong(), grant["part_size"]!!.jsonPrimitive.long)
        val url = grant.s("upload_url")
        assertTrue(url.startsWith("http://127.0.0.1/api/upload/"), url)
        // The declared size counts against the team's storage from the start.
        assertEquals(Triple(file.size.toLong(), "", "pending"), mediaRow(app, mediaId))

        val links = links(grant)
        assertEquals(setOf(1, 2), links.keys)
        assertEquals(200, putPart(links.getValue(1), slice(file, 1)))
        val status = client.call(path(url)).obj()
        assertEquals("open", status.s("state"))
        assertEquals(listOf(1), status["uploaded"]!!.jsonArray.map { it.jsonObject["part_number"]!!.jsonPrimitive.int })

        // A fresh link for part 2, as an uploader carrying on after a restart would ask.
        val more = client.call(path(url) + "/parts?from=2&count=100").obj()["parts"]!!.jsonArray
        assertEquals(1, more.size)
        assertEquals(200, putPart(more[0].jsonObject.s("url"), slice(file, 2)))

        val done = client.call(path(url) + "/complete", HttpMethod.Post)
        assertEquals(201, done.status.value, done.bodyAsText())
        val body = done.obj()
        assertEquals(mediaId, body.s("media_id"))
        assertEquals(file.size.toLong(), body["bytes"]!!.jsonPrimitive.long)
        assertEquals("image/png", body.s("mime"))
        assertTrue(body.s("sha256").startsWith("s3-etag:"), body.s("sha256"))
        val (bytes, tag, state) = mediaRow(app, mediaId)!!
        assertEquals(file.size.toLong(), bytes)
        assertTrue(tag.isNotEmpty() && state == "pending", "ready for the derive worker")

        // Completing again answers the same; the bytes are the file's.
        assertEquals(201, client.call(path(url) + "/complete", HttpMethod.Post).status.value)
        assertEquals("complete", client.call(path(url)).obj().s("state"))
        val key = app.mediaPaths.originalKey(mediaId, "image/png")
        s3.get(key)!!.use { assertContentEquals(file, it.body.readAllBytes()) }
        s3.deletePrefix(app.mediaPaths.folder(mediaId))
    }

    @Test
    fun `complete names the parts that never arrived`() = withApp { app, client, ownerKey ->
        val file = Random(1).nextBytes(part * 2 + 10)
        val grant = client.start(ownerKey, "logs.tar", "application/x-tar", file.size.toLong()).obj()
        val url = grant.s("upload_url")
        val links = links(grant)
        assertEquals(3, links.size)
        assertEquals(200, putPart(links.getValue(1), slice(file, 1)))
        val early = client.call(path(url) + "/complete", HttpMethod.Post)
        assertEquals(409, early.status.value)
        val missing = early.obj()
        assertEquals("parts_missing", missing.s("error"))
        assertEquals(listOf(2, 3), missing["missing"]!!.jsonArray.map { it.jsonPrimitive.int })
        // Still open: send them and complete.
        assertEquals(200, putPart(links.getValue(2), slice(file, 2)))
        assertEquals(200, putPart(links.getValue(3), slice(file, 3)))
        assertEquals(201, client.call(path(url) + "/complete", HttpMethod.Post).status.value)
        s3.get(app.mediaPaths.originalKey(grant.s("media_id"), "application/x-tar"))!!.use { assertContentEquals(file, it.body.readAllBytes()) }
        s3.deletePrefix(app.mediaPaths.folder(grant.s("media_id")))
    }

    @Test
    fun `parts that add up to the wrong size throw the upload away`() = withApp { app, client, ownerKey ->
        val file = Random(2).nextBytes(part + 500)
        val grant = client.start(ownerKey, "clip.bin", "application/octet-stream", file.size.toLong()).obj()
        val mediaId = grant.s("media_id")
        val links = links(grant)
        assertEquals(200, putPart(links.getValue(1), slice(file, 1)))
        assertEquals(200, putPart(links.getValue(2), slice(file, 2).copyOf(100)))
        val done = client.call(path(grant.s("upload_url")) + "/complete", HttpMethod.Post)
        assertEquals(400, done.status.value, done.bodyAsText())
        assertEquals("size_mismatch", done.obj().s("error"))
        assertNull(mediaRow(app, mediaId), "the media row and its reserved bytes are gone")
        assertNull(s3.head(app.mediaPaths.originalKey(mediaId, "application/octet-stream")), "and the object")
        assertEquals(403, client.call(path(grant.s("upload_url"))).status.value, "and the upload")
    }

    @Test
    fun `bytes that are not the declared type are refused`() = withApp { app, client, ownerKey ->
        val file = Random(3).nextBytes(1000)
        val grant = client.start(ownerKey, "fake.png", "image/png", file.size.toLong()).obj()
        assertEquals(200, putPart(links(grant).getValue(1), file))
        val done = client.call(path(grant.s("upload_url")) + "/complete", HttpMethod.Post)
        assertEquals(415, done.status.value)
        assertEquals("unsupported_type", done.obj().s("error"))
        assertNull(mediaRow(app, grant.s("media_id")))
    }

    @Test
    fun `the storage allowance is checked at the start and again at the end`() = withApp { app, client, ownerKey ->
        limitStorage(app, 3_000)
        val refused = client.start(ownerKey, "big.zip", "application/zip", 5_000)
        assertEquals(413, refused.status.value, refused.bodyAsText())
        assertEquals("storage_full", refused.obj().s("error"))
        assertEquals(0L, app.db.one("SELECT count(*) FROM multipart_uploads") { it.getLong(1) })

        // Room at the start; the allowance shrinks before the end, so the finished file doesn't fit.
        val file = Random(4).nextBytes(2_000)
        val grant = client.start(ownerKey, "small.zip", "application/zip", file.size.toLong()).obj()
        assertEquals(200, putPart(links(grant).getValue(1), file))
        limitStorage(app, 1_000)
        val done = client.call(path(grant.s("upload_url")) + "/complete", HttpMethod.Post)
        assertEquals(413, done.status.value, done.bodyAsText())
        assertEquals("storage_full", done.obj().s("error"))
        assertNull(mediaRow(app, grant.s("media_id")), "its bytes are given back")
        assertNull(s3.head(app.mediaPaths.originalKey(grant.s("media_id"), "application/zip")))
        limitStorage(app, null)
    }

    @Test
    fun `an aborted upload leaves nothing behind`() = withApp { app, client, ownerKey ->
        val file = Random(5).nextBytes(2_000)
        val grant = client.start(ownerKey, "draft.pdf", "application/pdf", file.size.toLong()).obj()
        assertEquals(200, putPart(links(grant).getValue(1), file))
        val url = path(grant.s("upload_url"))
        assertEquals(204, client.call(url, HttpMethod.Delete).status.value)
        assertNull(mediaRow(app, grant.s("media_id")))
        assertEquals(403, client.call(url).status.value)
        assertEquals(403, client.call("$url/complete", HttpMethod.Post).status.value)
        val key = app.mediaPaths.originalKey(grant.s("media_id"), "application/pdf")
        assertTrue(s3.listMultipartUploads(key).none { it.key == key }, "the bucket dropped its parts")
    }

    @Test
    fun `uploads nobody finishes are swept with their parts and media row`() = withApp { app, client, ownerKey ->
        val grant = client.start(ownerKey, "left.bin", "application/octet-stream", 2_000).obj()
        val mediaId = grant.s("media_id")
        assertEquals(200, putPart(links(grant).getValue(1), Random(6).nextBytes(2_000)))
        // The hourly media sweep leaves a file whose upload is still open.
        now += 2 * 3600_000L
        app.uploads.sweep()
        assertNotNull(mediaRow(app, mediaId))
        assertEquals(0, app.multipart.sweep(), "a day has not passed")
        now += MultipartUploads.IDLE_MS
        assertEquals(1, app.multipart.sweep())
        assertNull(mediaRow(app, mediaId))
        val key = app.mediaPaths.originalKey(mediaId, "application/octet-stream")
        assertTrue(s3.listMultipartUploads(key).none { it.key == key })
        assertEquals(403, client.call(path(grant.s("upload_url"))).status.value)
    }

    @Test
    fun `the bucket sweep aborts uploads older than any can live`() = withApp { app, _, _ ->
        val day = 24 * 3600_000L
        fun upload(ageMs: Long?) = S3Client.OpenUpload("k", "u", ageMs?.let { java.time.Instant.ofEpochMilli(now - it) })
        assertTrue(MultipartUploads.abandoned(upload(MultipartUploads.MAX_LIFETIME_MS + day + 1), now))
        assertTrue(!MultipartUploads.abandoned(upload(MultipartUploads.MAX_LIFETIME_MS), now), "a week old may still be someone's")
        assertTrue(!MultipartUploads.abandoned(upload(null), now), "no start time: left alone")

        // Against the bucket: a young upload stays. (SeaweedFS lists no start times, so it can't show one going.)
        val key = "orphans/${java.util.UUID.randomUUID()}/original.bin"
        val uploadId = s3.createMultipartUpload(key, "application/octet-stream")
        assertTrue(s3.listMultipartUploads("orphans/").any { it.uploadId == uploadId })
        app.multipart.sweepBucket()
        assertTrue(s3.listMultipartUploads("orphans/").any { it.uploadId == uploadId }, "a young one stays")
        s3.abortMultipartUpload(key, uploadId)
        assertTrue(s3.listMultipartUploads("orphans/").none { it.uploadId == uploadId })
    }

    @Test
    fun `agents start a large upload with create_upload`() = withApp { app, client, _ ->
        val (agent, token) = app.agents.mint("scout")
        val call = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"create_upload","arguments":{"filename":"run.mp4","mime":"video/mp4","bytes":${part * 3},"multipart":true}}}"""
        val answer = client.call("/mcp", HttpMethod.Post, token, "application/json", call.toByteArray()).bodyAsText()
        assertTrue("upload_url" in answer && "part_count" in answer, answer)
        val row = app.db.one("SELECT agent_id, author, bytes FROM media ORDER BY seq DESC LIMIT 1") { Triple(it.getString(1), it.getString(2), it.getLong(3)) }
        assertEquals(Triple(agent.id, "agent:${agent.id}", part * 3L), row)
        val upload = app.db.one("SELECT part_count FROM multipart_uploads") { it.getInt(1) }
        assertEquals(3, upload)
    }

    @Test
    fun `without a bucket the start says so and the old path still works`() = withApp(bucketed = false) { _, client, ownerKey ->
        val refused = client.start(ownerKey, "big.mp4", "video/mp4", 5_000_000_000)
        assertEquals(501, refused.status.value)
        assertEquals("not_supported", refused.obj().s("error"))
        val old = client.call("/api/media?filename=notes.txt", HttpMethod.Post, ownerKey, "text/plain", "the notes".toByteArray())
        assertEquals(201, old.status.value)
    }

    @Test
    fun `the old path is unchanged with a bucket`() = withApp { app, client, ownerKey ->
        val old = client.call("/api/media?filename=notes.txt", HttpMethod.Post, ownerKey, "text/plain", "the notes".toByteArray())
        assertEquals(201, old.status.value, old.bodyAsText())
        val media = old.obj()["media"]!!.jsonObject
        assertEquals(64, media.s("sha256").length, "a real SHA-256, as always")
        assertEquals(1_000_000L, app.uploads.limitFor("file"), "the per-kind caps still hold there")
        val tooBig = client.call("/api/media?filename=big.txt", HttpMethod.Post, ownerKey, "text/plain", ByteArray(1_000_001))
        assertEquals(400, tooBig.status.value)
        s3.deletePrefix(app.mediaPaths.folder(media.s("id")))
    }

    @Test
    fun `a start is checked like any upload`() = withApp { _, client, ownerKey ->
        assertEquals("invalid_argument", client.start(ownerKey, "", "video/mp4", 10).obj().s("error"))
        assertEquals("invalid_argument", client.start(ownerKey, "a.mp4", "video/mp4", 0).obj().s("error"))
        val huge = client.start(ownerKey, "a.mp4", "video/mp4", MultipartUploads.MAX_BYTES + 1)
        assertEquals(400, huge.status.value)
        assertEquals("too_large", huge.obj().s("error"))
        assertEquals(401, client.call("/api/media/uploads", HttpMethod.Post, null, "application/json", "{}".toByteArray()).status.value)
        // A token for another purpose, or a made-up one, opens nothing.
        assertEquals(403, client.call("/api/upload/01ARZ3NDEKTSV4RRFFQ69G5FAV.abc").status.value)
    }

    @Test
    fun `part sizes grow past 10000 parts and stay in whole MiB`() = withApp(bucketed = false) { app, _, _ ->
        val m = app.multipart
        m.minPartSize = MultipartUploads.DEFAULT_PART_SIZE
        assertEquals(MultipartUploads.DEFAULT_PART_SIZE, m.partSizeFor(1))
        assertEquals(MultipartUploads.DEFAULT_PART_SIZE, m.partSizeFor(10_000 * MultipartUploads.DEFAULT_PART_SIZE))
        val fiveTb = m.partSizeFor(MultipartUploads.MAX_BYTES)
        assertEquals(0L, fiveTb % (1024 * 1024))
        assertTrue((MultipartUploads.MAX_BYTES + fiveTb - 1) / fiveTb <= 10_000)
    }
}
