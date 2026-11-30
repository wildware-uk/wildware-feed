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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Originals over LARGE_MEDIA_BYTES (docs/HOSTING.md, "Large uploads"): measured where they lie,
 * a poster but never a playback copy, and never fetched whole to the server's disk.
 */
class LargeMediaDeriveTest {
    @TempDir
    lateinit var dir: Path

    private val tools = FfmpegTools()

    /** A short H.264 clip in a mov, which no browser plays as it is (so a small one would get a playback copy). */
    private fun clip(): ByteArray {
        val out = dir.resolve("src.mov")
        tools.ffmpeg(
            listOf(
                "-y", "-f", "lavfi", "-i", "testsrc=size=320x240:rate=24", "-f", "lavfi", "-i", "sine=frequency=440",
                "-t", "0.5", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", out.toString(),
            ),
        )
        return Files.readAllBytes(out)
    }

    private fun insert(db: Database, id: String, bytes: Int) = db.update(
        "INSERT INTO media (id, author, kind, mime, bytes, sha256, status, created_at) VALUES (?, 'human', 'video', 'video/quicktime', ?, 's3-etag:x-2', 'pending', 1)",
        id, bytes,
    )

    private fun derivatives(db: Database, id: String) = db.query("SELECT kind FROM derivatives WHERE media_id = ?", id) { it.getString(1) }

    private fun row(db: Database, id: String) =
        db.one("SELECT status, width, height, duration_ms FROM media WHERE id = ?", id) { listOf(it.getString(1), it.getLong(2), it.getLong(3), it.getLong(4)) }!!

    @Test
    fun `a large video on disk gets a poster and plays from its original`() {
        assumeTrue(tools.available, "needs ffmpeg")
        val db = Database.memory()
        val paths = MediaPaths(dir.toString())
        val derive = Derive(db, Bus(boot = "t"), paths, tools, workers = 1, largeBytes = 100)
        val bytes = clip()
        val id = "01J0LARGEVIDE0000000000000"
        Files.createDirectories(paths.dir(id))
        Files.write(paths.original(id, "video/quicktime"), bytes)
        insert(db, id, bytes.size)
        derive.process(id)
        assertEquals(listOf("ready", 320L, 240L), row(db, id).take(3))
        assertTrue((row(db, id)[3] as Long) > 0, "its length is measured")
        assertEquals(listOf("poster"), derivatives(db, id), "a poster, no playback copy")
        assertNull(derive.nextPlayback(), "and none is made later")
        derive.close()
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "S3_TEST_ENDPOINT", matches = ".+")
    fun `a large video in a bucket is read from a link and never fetched whole`() {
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
        val derive = Derive(db, Bus(boot = "t"), paths, tools, workers = 1, largeBytes = 100)
        val bytes = clip()
        val id = "01J0LARGEVIDE0000000000001"
        runBlocking { client.put(paths.originalKey(id, "video/quicktime"), bytes, "video/quicktime") }
        insert(db, id, bytes.size)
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
}
