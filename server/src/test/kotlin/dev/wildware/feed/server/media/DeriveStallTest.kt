package dev.wildware.feed.server.media

import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.events.Bus
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The derive worker never stalls (the outage of 15 Dec 2026): a playback copy gives way to an upload,
 * a hung ffmpeg is killed at the job's time limit, and an Error fails the media instead of looping.
 */
class DeriveStallTest {
    @TempDir
    lateinit var dir: Path

    private val pids = mutableListOf<Long>()

    @AfterTest
    fun killLeftovers() {
        for (pid in pids) ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
    }

    /** A fake ffmpeg or ffprobe: answers `-version`, otherwise writes its pid to [pidFile] and hangs. */
    private fun hanging(name: String, pidFile: Path): String {
        val script = dir.resolve(name)
        Files.writeString(
            script,
            "#!/bin/sh\ncase \"\$1\" in -version) echo fake; exit 0;; esac\necho \$\$ > '$pidFile'\nexec sleep 600\n",
        )
        script.toFile().setExecutable(true)
        return script.toString()
    }

    /** The pid the fake wrote, once it has started. */
    private fun pidOf(file: Path): Long {
        waitFor("the fake started") { Files.isRegularFile(file) && Files.readString(file).isNotBlank() }
        return Files.readString(file).trim().toLong().also { pids += it }
    }

    private fun alive(pid: Long) = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

    private fun waitFor(what: String, timeoutMs: Long = 10_000, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!done()) {
            assertTrue(System.currentTimeMillis() < deadline, "timed out waiting: $what")
            Thread.sleep(20)
        }
    }

    private fun Database.add(paths: MediaPaths, id: String, kind: String, mime: String, status: String) {
        Files.createDirectories(paths.dir(id))
        Files.write(paths.original(id, mime), byteArrayOf(1, 2, 3))
        update(
            "INSERT INTO media (id, author, kind, mime, bytes, sha256, status, created_at) VALUES (?, 'human', ?, ?, 3, 'abc', ?, 1)",
            id, kind, mime, status,
        )
    }

    private fun Database.status(id: String) = one("SELECT status FROM media WHERE id = ?", id) { it.getString(1) }

    @Test
    fun `an upload waiting behind a playback copy stops the copy and goes first`() {
        val pidFile = dir.resolve("ffmpeg.pid")
        val tools = FfmpegTools(ffmpeg = hanging("ffmpeg", pidFile), ffprobe = hanging("ffprobe", dir.resolve("ffprobe.pid")))
        val db = Database.memory()
        val paths = MediaPaths(dir.toString())
        val derive = Derive(db, Bus(boot = "t"), paths, tools, workers = 1, perTeam = 1)
        try {
            val video = "01J00000000000000000000V01"
            db.add(paths, video, "video", "video/mp4", "ready")
            derive.tick()
            // Its playback copy is being made (and, here, never ends).
            val pid = pidOf(pidFile)
            val upload = "01J00000000000000000000F01"
            db.add(paths, upload, "file", "application/pdf", "pending")
            waitFor("the upload is ready") {
                derive.tick()
                db.status(upload) == "ready"
            }
            waitFor("the copy's ffmpeg is gone") { !alive(pid) }
            // A copy that gave way is made again once nothing waits.
            Files.delete(pidFile)
            waitFor("the copy starts again") {
                derive.tick()
                Files.isRegularFile(pidFile) && Files.readString(pidFile).isNotBlank()
            }
            assertTrue(pidOf(pidFile) != pid)
        } finally {
            derive.close()
        }
    }

    @Test
    fun `a hung ffprobe is killed at the job's time limit and the media fails`() {
        val pidFile = dir.resolve("ffprobe.pid")
        val tools = FfmpegTools(ffmpeg = hanging("ffmpeg", dir.resolve("ffmpeg.pid")), ffprobe = hanging("ffprobe", pidFile))
        val db = Database.memory()
        val paths = MediaPaths(dir.toString())
        val derive = Derive(db, Bus(boot = "t"), paths, tools, workers = 1, jobTimeoutMs = 1_000)
        try {
            val id = "01J00000000000000000000V02"
            db.add(paths, id, "video", "video/mp4", "pending")
            derive.tick()
            val pid = pidOf(pidFile)
            waitFor("the media failed", timeoutMs = 8_000) { db.status(id) == "failed" }
            waitFor("the hung ffprobe is gone") { !alive(pid) }
            assertTrue(Files.readString(paths.dir(id).resolve("error.txt")).contains("timed out"))
            // Its slot is free: the next upload is derived.
            val next = "01J00000000000000000000F02"
            db.add(paths, next, "file", "application/pdf", "pending")
            waitFor("the next upload is ready") {
                derive.tick()
                db.status(next) == "ready"
            }
        } finally {
            derive.close()
        }
    }

    @Test
    fun `an Error thrown mid-derive fails the media and frees the worker`() {
        val root = dir.resolve("media")
        val broken = object : MediaStore by LocalMediaStore(root) {
            override fun <T> local(key: String, block: (Path) -> T): T? = throw StackOverflowError("thrown by the test")
        }
        val paths = MediaPaths(dir.toString(), broken)
        val db = Database.memory()
        val derive = Derive(db, Bus(boot = "t"), paths, FfmpegTools(), workers = 1, perTeam = 1)
        try {
            val bad = "01J00000000000000000000I01"
            db.add(paths, bad, "image", "image/png", "pending")
            val next = "01J00000000000000000000F03"
            db.add(paths, next, "file", "application/pdf", "pending")
            waitFor("both are settled") {
                derive.tick()
                db.status(bad) != "pending" && db.status(next) == "ready"
            }
            assertEquals("failed", db.status(bad), "marked failed, not retried for ever")
        } finally {
            derive.close()
        }
    }

    @Test
    fun `ffmpeg's output is read even when the common pool is busy`() {
        val script = dir.resolve("chatty")
        // 256 KB on each pipe: more than a pipe holds, so it blocks unless both are read while it runs.
        Files.writeString(
            script,
            "#!/bin/sh\ncase \"\$1\" in -version) exit 0;; esac\n" +
                "head -c 262144 /dev/zero | tr '\\0' 'x'\nhead -c 262144 /dev/zero | tr '\\0' 'y' >&2\nexit 0\n",
        )
        script.toFile().setExecutable(true)
        val tools = FfmpegTools(ffmpeg = script.toString())
        val pool = ForkJoinPool.commonPool()
        val gate = java.util.concurrent.CountDownLatch(1)
        val blockers = List(pool.parallelism) { pool.submit { gate.await(30, TimeUnit.SECONDS) } }
        try {
            org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(10)) {
                tools.ffmpeg(listOf("-i", "in", "out"))
            }
        } finally {
            gate.countDown()
            blockers.forEach { runCatching { it.get(5, TimeUnit.SECONDS) } }
        }
    }

    @Test
    fun `a playback copy that runs out of time is not retried in this run`() {
        val pidFile = dir.resolve("ffmpeg.pid")
        val tools = FfmpegTools(ffmpeg = hanging("ffmpeg", pidFile), ffprobe = hanging("ffprobe", dir.resolve("ffprobe.pid")))
        val db = Database.memory()
        val paths = MediaPaths(dir.toString())
        val derive = Derive(db, Bus(boot = "t"), paths, tools, workers = 1, jobTimeoutMs = 1_000)
        try {
            val video = "01J00000000000000000000V03"
            db.add(paths, video, "video", "video/mp4", "ready")
            derive.tick()
            val pid = pidOf(pidFile)
            waitFor("the copy's ffmpeg is gone", timeoutMs = 8_000) { !alive(pid) }
            assertNull(derive.nextPlayback(), "tried once per start")
            assertFalse(db.one("SELECT count(*) FROM derivatives WHERE media_id = ?", video) { it.getInt(1) }!! > 0)
        } finally {
            derive.close()
        }
    }
}
