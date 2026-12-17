package dev.wildware.feed.server.media

import dev.wildware.feed.server.Telemetry
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.db.Tenant
import dev.wildware.feed.server.db.Ulid
import dev.wildware.feed.server.events.Bus
import dev.wildware.feed.server.http.Wire
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Running ffmpeg and ffprobe the way the TS server does (spec/07 §5, TS `src/media/ffmpeg.ts`). */
class FfmpegTools(
    private val ffmpeg: String = "ffmpeg",
    private val ffprobe: String = "ffprobe",
    /** FFMPEG_THREADS: caps decoder and encoder threads (memory grows with them); null leaves it to ffmpeg. */
    private val threads: Int? = null,
) {
    data class Probe(val durationMs: Long?, val width: Int?, val height: Int?, val videoCodec: String?, val audioCodec: String?,
        /** The video stream's pixel format and profile (`yuv444p`, `High 4:4:4 Predictive`), when ffprobe says. */
        val pixFmt: String? = null, val profile: String? = null,
    )

    /** Whether ffmpeg can be run at all; a desktop install may not have it. */
    val available: Boolean by lazy { runCatching { run(ffmpeg, listOf("-version"), 10_000) }.isSuccess }

    fun probe(file: Path): Probe = probe(file.toString())

    /** [probe] of a file or a link ffmpeg can read (a presigned bucket URL: it asks for the byte ranges it needs). */
    fun probe(input: String): Probe {
        val out = run(ffprobe, listOf("-v", "error", "-print_format", "json", "-show_format", "-show_streams", input), PROBE_TIMEOUT_MS).first
        val parsed = runCatching { Wire.json.parseToJsonElement(out).jsonObject }.getOrElse { throw IllegalStateException("ffprobe returned output that is not JSON") }
        val streams = parsed["streams"]?.jsonArray?.map { it.jsonObject }.orEmpty()
        val format = parsed["format"]?.jsonObject
        if (format == null && streams.isEmpty()) throw IllegalStateException("ffprobe found no streams and no container in this file")
        val video = streams.firstOrNull { it.str("codec_type") == "video" }
        val audio = streams.firstOrNull { it.str("codec_type") == "audio" }
        return Probe(
            durationMs = seconds(format?.str("duration")) ?: seconds(video?.str("duration")),
            width = video?.get("width")?.jsonPrimitive?.intOrNull,
            height = video?.get("height")?.jsonPrimitive?.intOrNull,
            videoCodec = video?.str("codec_name"),
            audioCodec = audio?.str("codec_name"),
            pixFmt = video?.str("pix_fmt"),
            profile = video?.str("profile"),
        )
    }

    /** Runs ffmpeg, killed after [timeoutMs] (or sooner, at its [DeriveJob]'s limit). */
    fun ffmpeg(args: List<String>, timeoutMs: Long = FFMPEG_TIMEOUT_MS) {
        run(ffmpeg, listOf("-hide_banner", "-nostdin", "-loglevel", "error") + withThreads(args), timeoutMs)
    }

    /** `-threads N` before the input (decoding) and before the output file (encoding). */
    internal fun withThreads(args: List<String>): List<String> {
        val n = threads ?: return args
        val input = args.indexOf("-i").takeIf { it >= 0 } ?: return args
        val cap = listOf("-threads", n.toString())
        return args.subList(0, input) + cap + args.subList(input, args.size - 1) + cap + args.last()
    }

    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** `parseFloat`, whole milliseconds; null for missing, negative or not a number. */
    private fun seconds(value: String?): Long? {
        val parsed = value?.let { Regex("^\\s*[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?").find(it)?.value?.trim()?.toDoubleOrNull() } ?: return null
        return if (parsed.isFinite() && parsed >= 0) Math.round(parsed * 1000) else null
    }

    /**
     * stdout and stderr; a failure is `<binary> failed: <last 4 stderr lines>`. Stops at [timeoutMs],
     * at the end of the running [DeriveJob]'s time, or when that job is stopped; the process is killed
     * whichever way this ends (an interrupt too), so no ffmpeg outlives its job.
     */
    private fun run(binary: String, args: List<String>, timeoutMs: Long): Pair<String, String> {
        val job = DeriveJob.current.get()
        job?.check(binary)
        val process = try {
            ProcessBuilder(listOf(binary) + args).redirectInput(ProcessBuilder.Redirect.from(java.io.File("/dev/null").takeIf { it.exists() } ?: java.io.File("NUL"))).start()
        } catch (e: java.io.IOException) {
            throw IllegalStateException("$binary failed: ${e.message ?: "not found"} (is it installed?)")
        }
        try {
            // Read on threads of their own: on the shared pool they could wait behind other work while
            // the process blocks on a full pipe.
            val stdout = Drain(process.inputStream, "$binary-out")
            val stderr = Drain(process.errorStream, "$binary-err")
            val limit = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (!process.waitFor(WAIT_SLICE_MS, TimeUnit.MILLISECONDS)) {
                job?.check(binary)
                if (System.nanoTime() >= limit) throw IllegalStateException("$binary failed: timed out after $timeoutMs ms")
            }
            val err = stderr.text()
            if (process.exitValue() != 0) {
                val tail = err.trim().split('\n').takeLast(4).joinToString("; ").trim()
                throw IllegalStateException("$binary failed: ${tail.ifEmpty { "Command failed: $binary ${args.joinToString(" ")}" }}")
            }
            return stdout.text() to err
        } finally {
            if (process.isAlive) {
                process.descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly()
            }
        }
    }

    /** Reads a stream to its end on a daemon thread of its own. */
    private class Drain(stream: java.io.InputStream, name: String) {
        @Volatile private var bytes: ByteArray = ByteArray(0)
        private val thread = Thread({ bytes = runCatching { stream.use { it.readAllBytes() } }.getOrDefault(ByteArray(0)) }, name).apply {
            isDaemon = true
            start()
        }

        /** What was read; the process has ended, so the stream ends soon (unless a child it left holds it open). */
        fun text(): String {
            thread.join(DRAIN_WAIT_MS)
            return bytes.toString(Charsets.UTF_8)
        }
    }

    companion object {
        const val PROBE_TIMEOUT_MS = 30_000L
        /** The most one ffmpeg run may take: a thumbnail or a poster takes seconds. */
        const val FFMPEG_TIMEOUT_MS = 60_000L

        /** The most a video's poster frame may take; past it the video is ready without one. */
        const val POSTER_TIMEOUT_MS = 30_000L

        /** How often a running ffmpeg's job is checked for being stopped or out of time. */
        const val WAIT_SLICE_MS = 200L
        private const val DRAIN_WAIT_MS = 10_000L

        fun posterSeconds(durationMs: Long?): Double =
            if (durationMs == null || durationMs > 1200) 1.0 else maxOf(0.0, Math.round(durationMs / 2000.0 * 1000) / 1000.0)

        /** JS `String(n)` for a seek time. */
        fun js(n: Double): String = if (n == Math.floor(n)) n.toLong().toString() else n.toString()
    }
}

/**
 * One derive running on a worker, and its time limit. Every ffmpeg and ffprobe it runs checks the
 * limit ([FfmpegTools]) and is killed once past it.
 */
class DeriveJob(val id: String, val limitMs: Long) {
    private val startedNanos: Long = System.nanoTime()
    private val deadline = startedNanos + TimeUnit.MILLISECONDS.toNanos(limitMs)

    fun runningMs(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)

    /** How long the job has left before its limit; zero once past it. */
    fun remainingMs(): Long = maxOf(0L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))

    /** Throws a time-out failure once past the limit. */
    fun check(binary: String) {
        if (System.nanoTime() >= deadline) throw IllegalStateException("$binary failed: timed out: the derive ran past its limit of ${limitMs / 1000} s")
    }

    companion object {
        /** The job the current worker thread is running, if any. */
        val current = ThreadLocal<DeriveJob?>()
    }
}

/**
 * Turning uploaded originals into what cards show (spec/07 §5): WebP thumbnails at 640 and 1600 px
 * for images, a poster frame for video, a length for audio. Video is never transcoded: it plays as
 * uploaded. Thumbnails are encoded by ffmpeg's libwebp at quality 80 after undoing the EXIF
 * orientation, so their bytes differ from the TS server's but their sizes and types do not. Without
 * ffmpeg, an image is ready with its original only (spec/README.md, known differences).
 *
 * Every job is short and has a hard limit ([jobTimeoutMs]), so nothing waits long behind another.
 */
class Derive(
    private val db: Database,
    private val bus: Bus,
    private val paths: MediaPaths,
    private val tools: FfmpegTools = FfmpegTools(),
    private val clock: () -> Long = System::currentTimeMillis,
    /** DERIVE_WORKERS: how many media are derived at once (each may run an ffmpeg). */
    workers: Int = 2,
    /**
     * How many of one team's media may wait or be derived at once. With many teams it is one, so one
     * team's backlog never holds up another team's pictures (docs/HOSTING.md §7).
     */
    private val perTeam: Int = BATCH,
    /**
     * LARGE_MEDIA_BYTES: a picture bigger than this is never fetched whole to the server's disk: it is
     * measured from a presigned link and shown from its original, with no thumbnails.
     */
    private val largeBytes: Long = LARGE_BYTES,
    /** The most one derive (every ffmpeg it runs) may take; past it the job is killed. */
    private val jobTimeoutMs: Long = JOB_TIMEOUT_MS,
) {
    private class Produced(val kind: String, val width: Int?, val height: Int?, val name: String, val bytes: Long)
    private class Measured(val files: List<Produced>, val width: Int?, val height: Int?, val durationMs: Long?, val playbackWarning: String? = null)
    private class Row(val id: String, val kind: String, val mime: String, val sha256: String, val status: String)

    /**
     * Two lanes, so a picture never waits behind a video: [workers] threads for pictures, sounds and
     * files, and one of its own for videos (a probe and a poster grab each).
     */
    private val pool = Executors.newFixedThreadPool(workers) { r -> Thread(r, "media-derive").apply { isDaemon = true } }
    private val videoPool = Executors.newSingleThreadExecutor { r -> Thread(r, "media-derive-video").apply { isDaemon = true } }

    /** Media queued or being derived now, every team's. */
    private val queued = ConcurrentHashMap.newKeySet<String>()

    /** How many of each team's media are queued or being derived now, by team and lane. */
    private val inFlight = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    /** The jobs running on a worker now, by media id. */
    private val active = ConcurrentHashMap<String, DeriveJob>()

    /** When a slow job was last reported ([watch]). */
    private val lastWarned = java.util.concurrent.atomic.AtomicLong()

    /** For tests: told the team and how many of its media are in flight, each time one is queued. */
    internal var onQueued: ((team: String, inFlight: Int) -> Unit)? = null

    /**
     * One worker tick for this team: queue its pending media with bytes, oldest first, up to [perTeam]
     * at once in each lane (pictures and the rest; videos).
     */
    fun tick() {
        watch()
        lane(videos = false)
        lane(videos = true)
    }

    private fun lane(videos: Boolean) {
        val team = Tenant.id
        val count = inFlight.computeIfAbsent(if (videos) "$team/video" else team) { java.util.concurrent.atomic.AtomicInteger() }
        val room = perTeam - count.get()
        if (room <= 0) return
        // The ones already queued come first in the list, so ask for enough to get past them.
        val ids = db.query(
            "SELECT id FROM media WHERE team_id = :team AND status IN ('pending') AND sha256 <> '' AND " +
                (if (videos) "kind = 'video'" else "kind <> 'video'") + " ORDER BY seq LIMIT ?",
            minOf(BATCH, perTeam),
        ) { it.getString(1) }
        var added = 0
        for (id in ids) {
            if (added >= room) break
            if (!queue(if (videos) videoPool else pool, team, id, count) { process(id) }) continue
            added++
        }
    }

    /**
     * Says when a job has run [SLOW_MS] or more, at most once a [SLOW_MS]: a stuck worker shows in
     * the logs (and as a `derive.slow` event) rather than only as uploads that never get ready.
     */
    private fun watch() {
        val now = System.nanoTime()
        val last = lastWarned.get()
        if (last != 0L && now - last < TimeUnit.MILLISECONDS.toNanos(SLOW_MS)) return
        val slow = active.values.filter { it.runningMs() >= SLOW_MS }
        if (slow.isEmpty() || !lastWarned.compareAndSet(last, now)) return
        val waiting = maxOf(0, queued.size - active.size)
        for (job in slow) {
            System.err.println("derive: ${job.id} has run ${job.runningMs() / 1000} s; $waiting waiting for a worker")
            Telemetry.event(Telemetry.Level.WARN, "derive.slow", "duration_ms" to job.runningMs())
        }
    }

    /** Runs [job] for [team] on [lane], unless [id] is queued already; it is stopped at [jobTimeoutMs]. */
    private fun queue(
        lane: java.util.concurrent.ExecutorService,
        team: String,
        id: String,
        count: java.util.concurrent.atomic.AtomicInteger,
        job: () -> Unit,
    ): Boolean {
        if (!queued.add(id)) return false
        onQueued?.invoke(team, count.incrementAndGet())
        lane.execute {
            val handle = DeriveJob(id, jobTimeoutMs)
            active[id] = handle
            DeriveJob.current.set(handle)
            try {
                // The worker thread works for the team that queued it.
                Tenant.with(team) { job() }
            } catch (e: Throwable) {
                // Throwable: an Error must not kill the worker's bookkeeping or go unlogged.
                System.err.println("derive $id failed: $e")
            } finally {
                DeriveJob.current.remove()
                active.remove(id)
                val ms = handle.runningMs()
                if (ms >= LOGGED_MS) System.err.println("derive: $id took ${ms / 1000} s")
                queued.remove(id)
                count.decrementAndGet()
            }
        }
        return true
    }

    fun close() {
        pool.shutdownNow()
        videoPool.shutdownNow()
    }

    /** Derive one media; never throws for a bad file (it is marked failed instead), and a video never fails. */
    fun process(id: String) {
        val media = db.one("SELECT id, kind, mime, sha256, status FROM media WHERE team_id = :team AND id = ?", id) {
            Row(it.getString(1), it.getString(2), it.getString(3), it.getString(4), it.getString(5))
        } ?: return
        if (media.sha256.isEmpty() || media.status == "ready") return
        if (media.kind == "file") {
            runCatching { paths.store.delete(failureKey(id)) }
            ready(id, null, null, null)
            return
        }
        if (!Mime.isAllowed(media.mime)) return fail(id, "type is not servable: ${media.mime}")
        val measured = try {
            when (media.kind) {
                "video" -> video(media)
                "audio" -> audio(media)
                else -> if (isLarge(media)) largeImage(media) else image(media)
            }
        } catch (e: Throwable) {
            // Throwable: an Error here would otherwise leave the media pending, retried every second.
            return fail(id, reason(e))
        }
        for (f in measured.files) {
            db.update(
                "INSERT INTO derivatives (team_id, id, media_id, kind, path, bytes, width, height) VALUES (:team, ?, ?, ?, ?, ?, ?, ?) " +
                    "ON CONFLICT (media_id, kind, coalesce(width, -1)) DO UPDATE SET path = excluded.path, bytes = excluded.bytes, height = excluded.height",
                Ulid.next(clock()), id, f.kind, paths.relative(id, f.name), f.bytes, f.width, f.height,
            )
        }
        runCatching { paths.store.delete(failureKey(id)) }
        ready(id, measured.width, measured.height, measured.durationMs, measured.playbackWarning)
    }

    /**
     * A profile picture (migration 077): a 256 px square WebP, cropped from the middle, kept as a
     * `thumb` of width [AVATAR_SIZE] and served as `/media/<id>/avatar`. False when it can't be made
     * (no ffmpeg, or a picture it can't read): the avatar is then served from the original.
     */
    fun avatar(id: String): Boolean {
        val media = db.one("SELECT id, kind, mime, sha256, status FROM media WHERE team_id = :team AND id = ?", id) {
            Row(it.getString(1), it.getString(2), it.getString(3), it.getString(4), it.getString(5))
        } ?: return false
        if (media.kind != "image" || media.sha256.isEmpty() || !tools.available) return false
        val name = "thumb-$AVATAR_SIZE.webp"
        val made = runCatching {
            withFiles(media) { source, work ->
                val head = Files.newInputStream(source).use { it.readNBytes(256 * 1024) }
                val probe = tools.probe(source)
                val w = probe.width ?: throw IllegalStateException("Input file contains unsupported image format")
                val h = probe.height ?: throw IllegalStateException("Input file contains unsupported image format")
                if (w.toLong() * h.toLong() > MAX_PIXELS) throw IllegalStateException("the picture is too large: at most $MAX_PIXELS pixels")
                val square = "scale=$AVATAR_SIZE:$AVATAR_SIZE:force_original_aspect_ratio=increase:flags=lanczos,crop=$AVATAR_SIZE:$AVATAR_SIZE"
                val filters = listOfNotNull(Orientation.filter(Orientation.of(head)), square).joinToString(",")
                val target = work.resolve(name)
                tools.ffmpeg(
                    listOf("-y", "-noautorotate", "-i", source.toString(), "-frames:v", "1", "-vf", filters, "-c:v", "libwebp", "-quality", "80", "-f", "webp", target.toString()),
                )
                if (!Files.isRegularFile(target) || Files.size(target) == 0L) throw IllegalStateException("ffmpeg produced no avatar from this image")
                Measured(listOf(Produced("thumb", AVATAR_SIZE, AVATAR_SIZE, name, Files.size(target))), null, null, null)
            }
        }.getOrElse {
            System.err.println("avatar $id failed: ${reason(it)}")
            return false
        }
        for (f in made.files) {
            db.update(
                "INSERT INTO derivatives (team_id, id, media_id, kind, path, bytes, width, height) VALUES (:team, ?, ?, ?, ?, ?, ?, ?) " +
                    "ON CONFLICT (media_id, kind, coalesce(width, -1)) DO UPDATE SET path = excluded.path, bytes = excluded.bytes, height = excluded.height",
                Ulid.next(clock()), id, f.kind, paths.relative(id, f.name), f.bytes, f.width, f.height,
            )
        }
        return true
    }

    /** Called with a media id once its derive has finished and any playback warning is stored. Set by the app. */
    @Volatile var afterReady: (String) -> Unit = {}

    private fun ready(id: String, width: Int?, height: Int?, durationMs: Long?, playbackWarning: String? = null) {
        val payload = db.one(
            "UPDATE media SET status = 'ready', width = coalesce(?, width), height = coalesce(?, height), duration_ms = coalesce(?, duration_ms), playback_warning = ? " +
                "WHERE team_id = :team AND id = ? RETURNING id, update_id, message_id, request_id, kind",
            width, height, durationMs, playbackWarning, id,
        ) { rs ->
            fun s(i: Int) = rs.getString(i)?.let(::JsonPrimitive) ?: JsonNull
            buildJsonObject {
                put("mediaId", s(1)); put("updateId", s(2)); put("messageId", s(3)); put("requestId", s(4)); put("kind", s(5))
            }
        } ?: return
        bus.publish("media.ready", payload)
        if (playbackWarning != null) runCatching { afterReady(id) }
    }

    private fun failureKey(id: String) = paths.relative(id, "error.txt")

    private fun fail(id: String, reason: String) {
        System.err.println("derive $id failed: $reason")
        db.update("UPDATE media SET status = 'failed' WHERE team_id = :team AND id = ?", id)
        runCatching { paths.store.writeText(failureKey(id), "${Wire.isoOf(clock())} $reason\n") }
    }

    /**
     * Runs [block] with the original as a local file and an empty work folder, then moves what it
     * made into the store. The work folder is always removed.
     */
    private fun withFiles(media: Row, block: (source: Path, work: Path) -> Measured): Measured {
        val work = paths.workRoot.resolve(media.id)
        work.toFile().deleteRecursively()
        Files.createDirectories(work)
        try {
            val measured = paths.store.local(paths.originalKey(media.id, media.mime)) { source -> block(source, work) }
                ?: throw IllegalStateException("the original file is missing")
            for (f in measured.files) {
                paths.store.put(paths.relative(media.id, f.name), work.resolve(f.name), CONTENT_TYPES.getValue(f.name.substringAfterLast('.')))
            }
            return measured
        } finally {
            work.toFile().deleteRecursively()
        }
    }

    private fun reason(e: Throwable): String {
        val flat = (e.message ?: e.javaClass.simpleName).replace(Regex("\\s+"), " ").trim()
        return flat.ifEmpty { "unknown failure" }.take(500)
    }

    private fun image(media: Row): Measured = withFiles(media) { source, work -> image(source, work) }

    private fun image(source: Path, work: Path): Measured {
        val head = Files.newInputStream(source).use { it.readNBytes(256 * 1024) }
        val orientation = Orientation.of(head)
        if (!tools.available) {
            val dims = javax.imageio.ImageIO.createImageInputStream(source.toFile())?.use { input ->
                javax.imageio.ImageIO.getImageReaders(input).asSequence().firstOrNull()?.let { reader ->
                    reader.input = input
                    reader.getWidth(0) to reader.getHeight(0)
                }
            }
            val (w, h) = dims ?: (null to null)
            return if (Orientation.swapsAxes(orientation)) Measured(emptyList(), h, w, null) else Measured(emptyList(), w, h, null)
        }
        val probe = tools.probe(source)
        val rawW = probe.width ?: throw IllegalStateException("Input file contains unsupported image format")
        val rawH = probe.height ?: throw IllegalStateException("Input file contains unsupported image format")
        // A small file can claim a vast picture; decoding it would tie up a worker for minutes.
        if (rawW.toLong() * rawH.toLong() > MAX_PIXELS) throw IllegalStateException("the picture is too large: at most $MAX_PIXELS pixels")
        val (w, h) = if (Orientation.swapsAxes(orientation)) rawH to rawW else rawW to rawH
        val files = THUMB_WIDTHS.map { width ->
            val height = maxOf(1, Math.round(h.toDouble() * width / w).toInt())
            val name = "thumb-$width.webp"
            val target = work.resolve(name)
            val filters = listOfNotNull(Orientation.filter(orientation), "scale=$width:$height:flags=lanczos").joinToString(",")
            tools.ffmpeg(
                listOf("-y", "-noautorotate", "-i", source.toString(), "-frames:v", "1", "-vf", filters, "-c:v", "libwebp", "-quality", "80", "-f", "webp", target.toString()),
            )
            if (!Files.isRegularFile(target) || Files.size(target) == 0L) throw IllegalStateException("ffmpeg produced no thumbnail from this image")
            Produced("thumb", width, height, name, Files.size(target))
        }
        return Measured(files, w, h, null)
    }

    /**
     * Runs [block] on a way for ffmpeg into [media]'s original without fetching it: a presigned link
     * to the bucket object (ffmpeg reads only the ranges it needs), or the file itself on disk.
     */
    private fun <T> fromSource(media: Row, block: (source: String) -> T): T {
        val key = paths.originalKey(media.id, media.mime)
        paths.store.readLink(key, SOURCE_LINK_TTL)?.let { return block(it) }
        return paths.store.local(key) { block(it.toString()) } ?: throw IllegalStateException("the original file is missing")
    }

    /** A sound's length, when ffprobe can tell. */
    private fun audio(media: Row): Measured {
        val duration = if (tools.available) runCatching { fromSource(media) { tools.probe(it).durationMs } }.getOrNull() else null
        return Measured(emptyList(), null, null, duration)
    }

    /**
     * A video plays as uploaded: it gets its size and length (ffprobe) and one poster frame, within
     * [FfmpegTools.POSTER_TIMEOUT_MS]. It is ready whatever happens: without a poster, or without its
     * measurements, when ffmpeg can't make them.
     */
    private fun video(media: Row): Measured {
        if (!tools.available) return Measured(emptyList(), null, null, null)
        return fromSource(media) { source -> video(media, source) }
    }

    private fun video(media: Row, source: String): Measured {
        val probe = runCatching { tools.probe(source) }.onFailure { System.err.println("derive ${media.id}: not measured: ${reason(it)}") }.getOrNull()
        val warning = probe?.let { PlaybackCheck.warning(it.videoCodec, it.pixFmt, it.profile) }
        if ((probe?.width ?: 0).toLong() * (probe?.height ?: 0).toLong() > MAX_PIXELS) return Measured(emptyList(), probe?.width, probe?.height, probe?.durationMs, warning)
        val work = paths.workRoot.resolve(media.id)
        work.toFile().deleteRecursively()
        Files.createDirectories(work)
        try {
            val poster = work.resolve("poster.jpg")
            fun made() = Files.isRegularFile(poster) && Files.size(poster) > 0L
            // Both tries share the poster's time limit. The second, from the very start, is for a clip
            // shorter than the first seek (its length unknown, say).
            val started = System.nanoTime()
            for (seek in listOf(FfmpegTools.js(FfmpegTools.posterSeconds(probe?.durationMs)), "0").distinct()) {
                val left = FfmpegTools.POSTER_TIMEOUT_MS - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                if (left < 1000) break
                runCatching {
                    tools.ffmpeg(
                        listOf("-y", "-ss", seek, "-i", source, "-frames:v", "1", "-an", "-q:v", "3", "-f", "image2", poster.toString()),
                        left,
                    )
                }.onFailure { System.err.println("derive ${media.id}: no poster at $seek s: ${reason(it)}") }
                if (made()) break
            }
            if (!made()) return Measured(emptyList(), probe?.width, probe?.height, probe?.durationMs, warning)
            val dims = runCatching { javax.imageio.ImageIO.read(poster.toFile())?.let { it.width to it.height } }.getOrNull()
            val made = Produced("poster", dims?.first ?: probe?.width, dims?.second ?: probe?.height, "poster.jpg", Files.size(poster))
            paths.store.put(paths.relative(media.id, made.name), poster, "image/jpeg")
            return Measured(listOf(made), probe?.width ?: dims?.first, probe?.height ?: dims?.second, probe?.durationMs, warning)
        } finally {
            work.toFile().deleteRecursively()
        }
    }

    /** Whether [media]'s original is over [largeBytes], so it is measured from a link and never fetched whole. */
    private fun isLarge(media: Row): Boolean = (paths.store.size(paths.originalKey(media.id, media.mime)) ?: 0L) > largeBytes

    /** A picture over [largeBytes]: measured where it lies, no thumbnails; still ready when it can't be measured. */
    private fun largeImage(media: Row): Measured {
        if (!tools.available) return Measured(emptyList(), null, null, null)
        val probe = runCatching { fromSource(media) { tools.probe(it) } }.getOrNull()
        return Measured(emptyList(), probe?.width, probe?.height, null)
    }

    companion object {
        val THUMB_WIDTHS = listOf(640, 1600)

        /** A profile picture's side, in pixels (migration 077). */
        const val AVATAR_SIZE = 256

        /** The most pixels a picture (or a video frame) may have: about 50 million, 8K is 33 million. */
        const val MAX_PIXELS = 50_000_000L
        private val CONTENT_TYPES = mapOf("webp" to "image/webp", "jpg" to "image/jpeg")
        const val WORKER_INTERVAL_MS = 1000L

        /** Most of one team's media queued in one tick. */
        const val BATCH = 50

        /** LARGE_MEDIA_BYTES's default: 2 GiB. */
        const val LARGE_BYTES = 2L * 1024 * 1024 * 1024

        /** The most one derive may take, every ffmpeg in it together: a video's probe and poster, or a picture's thumbnails. */
        const val JOB_TIMEOUT_MS = 2 * 60_000L

        /** A job running this long is reported as slow ([watch]). */
        const val SLOW_MS = 60_000L

        /** A job that took this long is logged when it ends. */
        private const val LOGGED_MS = 10_000L

        /** How long the link ffmpeg reads an original from works: longer than any job. */
        val SOURCE_LINK_TTL: java.time.Duration = java.time.Duration.ofMinutes(15)
    }
}
