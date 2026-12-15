package dev.wildware.feed.server.media

import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.events.Bus
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The derive worker never stalls (the outage of 15 Dec 2026): a hung ffmpeg is killed at the job's
 * time limit, a video is ready even then, and an Error fails the media instead of looping.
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
    fun `a hung ffprobe on a picture is killed at the time limit and the picture fails`() {
        val pidFile = dir.resolve("ffprobe.pid")
        val tools = FfmpegTools(ffmpeg = hanging("ffmpeg", dir.resolve("ffmpeg.pid")), ffprobe = hanging("ffprobe", pidFile))
        val db = Database.memory()
        val paths = MediaPaths(dir.toString())
        val derive = Derive(db, Bus(boot = "t"), paths, tools, workers = 1, jobTimeoutMs = 1_000)
        try {
            val id = "01J00000000000000000000I02"
            db.add(paths, id, "image", "image/png", "pending")
            derive.tick()
            val pid = pidOf(pidFile)
            waitFor("the media failed", timeoutMs = 8_000) { db.status(id) == "failed" }
            waitFor("the hung ffprobe is gone") { !alive(pid) }
            // The status is set before error.txt is written, so wait for the file too.
            val error = paths.dir(id).resolve("error.txt")
            waitFor("the reason is written") { Files.exists(error) }
            assertTrue(Files.readString(error).contains("timed out"))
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

    /** A fake that fails at once (as ffprobe does on a file it can't read). */
    private fun failing(name: String): String {
        val script = dir.resolve(name)
        Files.writeString(script, "#!/bin/sh\ncase \"\$1\" in -version) echo fake; exit 0;; esac\necho 'Invalid data' >&2\nexit 1\n")
        script.toFile().setExecutable(true)
        return script.toString()
    }

    @Test
    fun `a hung poster grab is killed at the time limit and the video is ready without a poster`() {
        val pidFile = dir.resolve("ffmpeg.pid")
        val tools = FfmpegTools(ffmpeg = hanging("ffmpeg", pidFile), ffprobe = failing("ffprobe"))
        val db = Database.memory()
        val paths = MediaPaths(dir.toString())
        val derive = Derive(db, Bus(boot = "t"), paths, tools, workers = 1, jobTimeoutMs = 1_000)
        try {
            val id = "01J00000000000000000000V04"
            db.add(paths, id, "video", "video/mp4", "pending")
            derive.tick()
            val pid = pidOf(pidFile)
            waitFor("the video is ready", timeoutMs = 8_000) { db.status(id) == "ready" }
            waitFor("the hung ffmpeg is gone") { !alive(pid) }
            assertEquals(0, db.one("SELECT count(*) FROM derivatives WHERE media_id = ?", id) { it.getInt(1) })
        } finally {
            derive.close()
        }
    }

    @Test
    fun `a picture never waits behind a video whose ffmpeg hangs`() {
        assumeTrue(FfmpegTools().available, "needs ffmpeg")
        // Real ffmpeg, except a video's poster grab, which hangs.
        val pidFile = dir.resolve("poster.pid")
        val script = dir.resolve("ffmpeg")
        Files.writeString(script, "#!/bin/sh\ncase \"\$*\" in *image2*) echo \$\$ > '$pidFile'; exec sleep 600;; esac\nexec ffmpeg \"\$@\"\n")
        script.toFile().setExecutable(true)
        val tools = FfmpegTools(ffmpeg = script.toString())
        val db = Database.memory()
        val paths = MediaPaths(dir.toString())
        val derive = Derive(db, Bus(boot = "t"), paths, tools, workers = 1, perTeam = 1, jobTimeoutMs = 60_000)
        try {
            val video = "01J00000000000000000000V05"
            db.add(paths, video, "video", "video/mp4", "pending")
            val picture = "01J00000000000000000000I05"
            Files.createDirectories(paths.dir(picture))
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(64, 48, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", paths.original(picture, "image/png").toFile())
            db.update(
                "INSERT INTO media (id, author, kind, mime, bytes, sha256, status, created_at) VALUES (?, 'human', 'image', 'image/png', 1, 'abc', 'pending', 2)",
                picture,
            )
            waitFor("the picture has its thumbnails", timeoutMs = 10_000) {
                derive.tick()
                db.status(picture) == "ready"
            }
            // Videos have a worker of their own: the picture didn't wait for the hung poster grab.
            pidOf(pidFile)
            assertEquals("pending", db.status(video), "the video's poster grab still hangs")
            // The real limits are short too: no derive holds a worker for long.
            assertTrue(FfmpegTools.POSTER_TIMEOUT_MS <= 30_000 && Derive.JOB_TIMEOUT_MS <= 2 * 60_000)
        } finally {
            derive.close()
        }
    }

    @Test
    fun `a child ffmpeg starts is killed with it`() {
        val childFile = dir.resolve("child.pid")
        val script = dir.resolve("ffmpeg")
        Files.writeString(script, "#!/bin/sh\ncase \"\$1\" in -version) echo fake; exit 0;; esac\nsleep 600 &\necho \$! > '$childFile'\nwait\n")
        script.toFile().setExecutable(true)
        val tools = FfmpegTools(ffmpeg = script.toString(), ffprobe = failing("ffprobe"))
        val db = Database.memory()
        val paths = MediaPaths(dir.toString())
        val derive = Derive(db, Bus(boot = "t"), paths, tools, workers = 1, jobTimeoutMs = 1_000)
        try {
            val id = "01J00000000000000000000V06"
            db.add(paths, id, "video", "video/mp4", "pending")
            derive.tick()
            val child = pidOf(childFile)
            waitFor("the video is ready", timeoutMs = 8_000) { db.status(id) == "ready" }
            waitFor("the child is gone") { !alive(child) }
        } finally {
            derive.close()
        }
    }

    @Test
    fun `a bucket fetch that stops sending gives up instead of holding the worker`() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val release = java.util.concurrent.CountDownLatch(1)
        server.createContext("/") { exchange ->
            exchange.sendResponseHeaders(200, 1_000_000)
            exchange.responseBody.write(ByteArray(100))
            exchange.responseBody.flush()
            // Then nothing more, until the test ends.
            release.await(60, TimeUnit.SECONDS)
            runCatching { exchange.close() }
        }
        server.executor = java.util.concurrent.Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        server.start()
        try {
            val client = S3Client("http://127.0.0.1:${server.address.port}", "bucket", "key", "secret")
            val store = S3MediaStore(client, dir.resolve("fetch"), stallMs = 1_000)
            val failure = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                java.time.Duration.ofSeconds(10),
                org.junit.jupiter.api.function.ThrowingSupplier { runCatching { store.local("01/x/original.png") { "read" } }.exceptionOrNull() },
            )
            assertTrue(failure?.message.orEmpty().contains("timed out: no data"), "failure: $failure")
        } finally {
            release.countDown()
            server.stop(0)
        }
    }
}
