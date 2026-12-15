package dev.wildware.feed.server.media

import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.events.Bus
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A video plays as uploaded: it is measured and gets one poster frame, and is never transcoded. */
class VideoDeriveTest {
    @TempDir
    lateinit var dir: Path

    private val tools = FfmpegTools()

    /** A short test-pattern clip with sound, H.264 and AAC. */
    private fun clip(width: Int, height: Int, ext: String): ByteArray {
        val out = dir.resolve("src-${width}x$height.$ext")
        tools.ffmpeg(
            listOf(
                "-y", "-f", "lavfi", "-i", "testsrc=size=${width}x$height:rate=24", "-f", "lavfi", "-i", "sine=frequency=440",
                "-t", "0.5", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", out.toString(),
            ),
        )
        return Files.readAllBytes(out)
    }

    private fun insert(db: Database, id: String, mime: String, bytes: Int) = db.update(
        "INSERT INTO media (id, author, kind, mime, bytes, sha256, status, created_at) VALUES (?, 'human', 'video', ?, ?, 'abc', 'pending', 1)",
        id, mime, bytes,
    )

    private fun derivatives(db: Database, id: String) = db.query("SELECT kind FROM derivatives WHERE media_id = ?", id) { it.getString(1) }

    private fun row(db: Database, id: String) =
        db.one("SELECT status, width, height, duration_ms FROM media WHERE id = ?", id) { listOf(it.getString(1), it.getLong(2), it.getLong(3), it.getLong(4)) }!!

    @Test
    fun `a video is ready with its size, its length and a poster, and nothing else is made`() {
        assumeTrue(tools.available, "needs ffmpeg")
        val db = Database.memory()
        val paths = MediaPaths(dir.toString())
        val derive = Derive(db, Bus(boot = "t"), paths, tools, workers = 1)
        try {
            // An mp4 that plays in a browser, and a mov that doesn't: neither is transcoded.
            for ((id, mime, size) in listOf(
                Triple("01J0VIDE0000000000000000M1", "video/mp4", 1920 to 1080),
                Triple("01J0VIDE0000000000000000Q1", "video/quicktime", 320 to 240),
            )) {
                val bytes = clip(size.first, size.second, Mime.extensionOf(mime)!!)
                Files.createDirectories(paths.dir(id))
                Files.write(paths.original(id, mime), bytes)
                insert(db, id, mime, bytes.size)
                derive.process(id)
                assertEquals(listOf("ready", size.first.toLong(), size.second.toLong()), row(db, id).take(3), mime)
                assertTrue((row(db, id)[3] as Long) > 0, "its length is measured")
                assertEquals(listOf("poster"), derivatives(db, id), "a poster, no playback copy")
                Files.list(paths.dir(id)).use { files ->
                    assertEquals(setOf(paths.original(id, mime).fileName.toString(), "poster.jpg"), files.map { it.fileName.toString() }.toList().toSet())
                }
            }
        } finally {
            derive.close()
        }
    }

    @Test
    fun `a video ffmpeg can't read is still ready, without a poster`() {
        assumeTrue(tools.available, "needs ffmpeg")
        val db = Database.memory()
        val paths = MediaPaths(dir.toString())
        val derive = Derive(db, Bus(boot = "t"), paths, tools, workers = 1)
        try {
            val id = "01J0VIDE0000000000000000B1"
            Files.createDirectories(paths.dir(id))
            Files.write(paths.original(id, "video/mp4"), ByteArray(4096) { (it * 31).toByte() })
            insert(db, id, "video/mp4", 4096)
            derive.process(id)
            assertEquals("ready", row(db, id)[0])
            assertEquals(emptyList(), derivatives(db, id))
        } finally {
            derive.close()
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "S3_TEST_ENDPOINT", matches = ".+")
    fun `a video in a bucket is read from a link and never fetched whole`() {
        assumeTrue(tools.available, "needs ffmpeg")
        val client = S3Client(
            System.getenv("S3_TEST_ENDPOINT"), System.getenv("S3_TEST_BUCKET") ?: "feed-test",
            System.getenv("S3_TEST_ACCESS_KEY_ID").orEmpty(), System.getenv("S3_TEST_SECRET_ACCESS_KEY").orEmpty(),
        )
        S3TestBucket.ensure(client, System.getenv("S3_TEST_BUCKET") ?: "feed-test")
        val real = S3MediaStore(client, dir.resolve("fetch"))
        // Any whole fetch fails the test.
        val store = object : MediaStore by real {
            override fun <T> local(key: String, block: (Path) -> T): T? = throw AssertionError("fetched $key whole")
            override fun read(key: String, start: Long, length: Long): InputStream? = real.read(key, start, length)
        }
        val db = Database.memory()
        val paths = MediaPaths(dir.toString(), store)
        val derive = Derive(db, Bus(boot = "t"), paths, tools, workers = 1)
        val bytes = clip(320, 240, "mov")
        val id = "01J0VIDE0000000000000000S1"
        runBlocking { client.put(paths.originalKey(id, "video/quicktime"), bytes, "video/quicktime") }
        insert(db, id, "video/quicktime", bytes.size)
        try {
            derive.process(id)
            assertEquals(listOf("ready", 320L, 240L), row(db, id).take(3))
            assertEquals(listOf("poster"), derivatives(db, id))
            assertNotNull(runBlocking { client.head(paths.relative(id, "poster.jpg")) }, "the poster is in the bucket")
        } finally {
            runBlocking { client.deletePrefix(paths.folder(id)) }
            derive.close()
        }
    }

    @Test
    fun `an mp4 copy made before is still served, and deriving again leaves it`() {
        val db = Database.memory()
        val paths = MediaPaths(dir.toString())
        val id = "01J0V1DE0000000000000000C1"
        Files.createDirectories(paths.dir(id))
        Files.write(paths.original(id, "video/quicktime"), ByteArray(64))
        Files.write(paths.dir(id).resolve("playback.mp4"), ByteArray(32))
        insert(db, id, "video/quicktime", 64)
        db.update(
            "INSERT INTO derivatives (id, media_id, kind, path, bytes, width, height) VALUES ('01J0V1DE0000000000000000D1', ?, 'mp4', ?, 32, 1280, 720)",
            id, paths.relative(id, "playback.mp4"),
        )
        // A pending video derives again (the server restarted mid-derive, say): the copy stays.
        val derive = Derive(db, Bus(boot = "t"), paths, tools, workers = 1)
        try {
            derive.process(id)
        } finally {
            derive.close()
        }
        assertEquals("ready", row(db, id)[0])
        assertTrue("mp4" in derivatives(db, id))
        val served = assertNotNull(Serve(db, paths).open(id, "video"))
        assertEquals("video/mp4", served.mime)
        assertEquals(paths.relative(id, "playback.mp4"), served.key)
    }
}
