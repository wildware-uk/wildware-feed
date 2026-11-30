package dev.wildware.feed.server.media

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
    data class Probe(val durationMs: Long?, val width: Int?, val height: Int?, val videoCodec: String?, val audioCodec: String?)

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
        )
    }

    fun ffmpeg(args: List<String>) {
        run(ffmpeg, listOf("-hide_banner", "-nostdin", "-loglevel", "error") + withThreads(args), FFMPEG_TIMEOUT_MS)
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

    /** stdout and stderr; a failure is `<binary> failed: <last 4 stderr lines>`. */
    private fun run(binary: String, args: List<String>, timeoutMs: Long): Pair<String, String> {
        val process = try {
            ProcessBuilder(listOf(binary) + args).redirectInput(ProcessBuilder.Redirect.from(java.io.File("/dev/null").takeIf { it.exists() } ?: java.io.File("NUL"))).start()
        } catch (e: java.io.IOException) {
            throw IllegalStateException("$binary failed: ${e.message ?: "not found"} (is it installed?)")
        }
        val stdout = java.util.concurrent.CompletableFuture.supplyAsync { process.inputStream.readAllBytes().toString(Charsets.UTF_8) }
        val stderr = java.util.concurrent.CompletableFuture.supplyAsync { process.errorStream.readAllBytes().toString(Charsets.UTF_8) }
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            throw IllegalStateException("$binary failed: timed out after $timeoutMs ms")
        }
        val err = stderr.get()
        if (process.exitValue() != 0) {
            val tail = err.trim().split('\n').takeLast(4).joinToString("; ").trim()
            throw IllegalStateException("$binary failed: ${tail.ifEmpty { "Command failed: $binary ${args.joinToString(" ")}" }}")
        }
        return stdout.get() to err
    }

    companion object {
        const val PROBE_TIMEOUT_MS = 30_000L
        const val FFMPEG_TIMEOUT_MS = 15 * 60_000L

        fun posterSeconds(durationMs: Long?): Double =
            if (durationMs == null || durationMs > 1200) 1.0 else maxOf(0.0, Math.round(durationMs / 2000.0 * 1000) / 1000.0)

        fun webPlayable(mime: String, p: Probe): Boolean {
            val (video, audio) = when (mime) {
                "video/mp4" -> listOf("h264") to listOf("aac", "mp3")
                "video/webm" -> listOf("vp8", "vp9", "av1") to listOf("opus", "vorbis")
                else -> return false
            }
            if (p.videoCodec == null || p.videoCodec !in video) return false
            return p.audioCodec == null || p.audioCodec in audio
        }

        /** JS `String(n)` for a seek time. */
        fun js(n: Double): String = if (n == Math.floor(n)) n.toLong().toString() else n.toString()
    }
}

/**
 * Turning uploaded originals into what cards show (spec/07 §5): WebP thumbnails at 640 and 1600 px
 * for images, a poster and a playback copy for video (an mp4 of at most 1280x720, see [playbackArgs]),
 * a duration for audio. A video that already plays in a browser is ready with its poster and gets
 * its playback copy after, when nothing else is waiting ([tick]); one that doesn't is ready once
 * its copy is made. Thumbnails are encoded by ffmpeg's libwebp at quality 80 after undoing the EXIF
 * orientation, so their bytes differ from the TS server's but their sizes and types do not. Without
 * ffmpeg, an image is ready with its original only (spec/README.md, known differences).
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
     * LARGE_MEDIA_BYTES: an original bigger than this is never fetched whole to the server's disk or
     * transcoded. A video gets its poster and measurements from a presigned link (ffmpeg reads
     * only the ranges it needs) and plays from its original; a picture is shown from its original;
     * a sound is measured from the link. Keeps a multi-GB video from swamping a small dyno.
     */
    private val largeBytes: Long = LARGE_BYTES,
) {
    private class Produced(val kind: String, val width: Int?, val height: Int?, val name: String, val bytes: Long)
    private class Measured(val files: List<Produced>, val width: Int?, val height: Int?, val durationMs: Long?)
    private class Row(val id: String, val kind: String, val mime: String, val sha256: String, val status: String)

    private val pool = Executors.newFixedThreadPool(workers) { r -> Thread(r, "media-derive").apply { isDaemon = true } }
    private val queued = ConcurrentHashMap.newKeySet<String>()

    /** How many of each team's media are queued or being derived now. */
    private val inFlight = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    /** How many jobs are queued or running, every team's: playback copies wait for none. */
    private val running = java.util.concurrent.atomic.AtomicInteger()

    /**
     * When this server started. A playback copy tried before then and still missing was cut off by a
     * restart (or failed), so it gets one more try per start rather than none.
     */
    private val startedAt = clock()

    /** Teams found with no playback copy to make, until when they aren't asked again. */
    private val playbackIdleUntil = ConcurrentHashMap<String, Long>()

    /** For tests: told the team and how many of its media are in flight, each time one is queued. */
    internal var onQueued: ((team: String, inFlight: Int) -> Unit)? = null

    /** One worker tick for this team: queue its pending media with bytes, oldest first, up to [perTeam] at once. */
    fun tick() {
        val team = Tenant.id
        val count = inFlight.computeIfAbsent(team) { java.util.concurrent.atomic.AtomicInteger() }
        val room = perTeam - count.get()
        if (room <= 0) return
        // The ones already queued come first in the list, so ask for enough to get past them.
        val ids = db.query(
            "SELECT id FROM media WHERE team_id = :team AND status IN ('pending') AND sha256 <> '' ORDER BY seq LIMIT ?", minOf(BATCH, perTeam),
        ) { it.getString(1) }
        var added = 0
        for (id in ids) {
            if (added >= room) break
            if (!queue(team, id, count) { process(id) }) continue
            added++
        }
        // Playback copies come last: one at a time, only while no upload anywhere is waiting. A team
        // with none to make is asked again in a while, or as soon as it has something new.
        if (ids.isNotEmpty()) {
            playbackIdleUntil.remove(team)
        } else if (running.get() == 0 && clock() >= (playbackIdleUntil[team] ?: 0L)) {
            val id = nextPlayback()
            if (id == null) playbackIdleUntil[team] = clock() + PLAYBACK_IDLE_MS else queue(team, id, count) { playback(id) }
        }
    }

    /** Runs [job] for [team] on the pool, unless [id] is queued already. */
    private fun queue(team: String, id: String, count: java.util.concurrent.atomic.AtomicInteger, job: () -> Unit): Boolean {
        if (!queued.add(id)) return false
        running.incrementAndGet()
        onQueued?.invoke(team, count.incrementAndGet())
        pool.execute {
            try {
                // The worker thread works for the team that queued it.
                Tenant.with(team) { job() }
            } catch (e: Exception) {
                System.err.println("derive $id failed: $e")
            } finally {
                queued.remove(id)
                count.decrementAndGet()
                running.decrementAndGet()
            }
        }
        return true
    }

    /**
     * The newest ready video of this team with no playback copy of 720p or less, not tried before
     * (migration 078): one made before every video had one, or one that plays as uploaded.
     */
    internal fun nextPlayback(): String? = db.one(
        "SELECT m.id FROM media AS m WHERE m.team_id = :team AND m.kind = 'video' AND m.status = 'ready' AND m.sha256 <> '' " +
            "AND m.bytes <= $largeBytes " +
            "AND m.removed_at IS NULL AND (m.playback_tried_at IS NULL OR m.playback_tried_at < ?) AND NOT EXISTS (" +
            "SELECT 1 FROM derivatives AS d WHERE d.team_id = :team AND d.media_id = m.id AND d.kind = 'mp4' AND " +
            "((d.width <= $PLAYBACK_LONG AND d.height <= $PLAYBACK_SHORT) OR (d.width <= $PLAYBACK_SHORT AND d.height <= $PLAYBACK_LONG))" +
            ") ORDER BY m.seq DESC LIMIT 1",
        startedAt,
    ) { it.getString(1) }

    /**
     * Makes a ready video's playback copy and puts it in place of any older mp4 (which is then
     * removed). Tried once per server start, whatever happens, so a video that can't be converted isn't
     * tried again until the next start, and one a restart cut off is tried again.
     */
    fun playback(id: String) {
        val claimed = db.update(
            "UPDATE media SET playback_tried_at = ? WHERE team_id = :team AND id = ? AND (playback_tried_at IS NULL OR playback_tried_at < ?)",
            clock(), id, startedAt,
        )
        if (claimed == 0) return
        val media = db.one("SELECT id, kind, mime, sha256, status FROM media WHERE team_id = :team AND id = ? AND removed_at IS NULL", id) {
            Row(it.getString(1), it.getString(2), it.getString(3), it.getString(4), it.getString(5))
        } ?: return
        if (media.kind != "video" || media.status != "ready" || media.sha256.isEmpty() || !tools.available || !Mime.isAllowed(media.mime)) return
        if (isLarge(media)) return
        val older = db.query("SELECT path FROM derivatives WHERE team_id = :team AND media_id = ? AND kind = 'mp4'", id) { it.getString(1) }
        val made = try {
            withFiles(media) { source, work -> Measured(listOf(playbackCopy(source, work)), null, null, null) }
        } catch (e: Exception) {
            System.err.println("playback copy $id failed: ${reason(e)}")
            return
        }
        val copy = made.files.single()
        val path = paths.relative(id, copy.name)
        db.update("DELETE FROM derivatives WHERE team_id = :team AND media_id = ? AND kind = 'mp4' AND path <> ?", id, path)
        db.update(
            "INSERT INTO derivatives (team_id, id, media_id, kind, path, bytes, width, height) VALUES (:team, ?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT (media_id, kind, coalesce(width, -1)) DO UPDATE SET path = excluded.path, bytes = excluded.bytes, height = excluded.height",
            Ulid.next(clock()), id, copy.kind, path, copy.bytes, copy.width, copy.height,
        )
        for (old in older) if (old != path) runCatching { paths.store.delete(old) }
        // Tells the apps the card's media changed, so they switch to the copy.
        ready(id, null, null, null)
    }

    fun close() = pool.shutdownNow()

    /** Derive one media; never throws for a bad file (it is marked failed instead). */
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
            if (isLarge(media)) {
                large(media)
            } else {
                when (media.kind) {
                    "video" -> video(media)
                    "audio" -> audio(media)
                    else -> image(media)
                }
            }
        } catch (e: Exception) {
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
        ready(id, measured.width, measured.height, measured.durationMs)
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
            System.err.println("avatar $id failed: ${reason(it as? Exception ?: RuntimeException(it))}")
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

    private fun ready(id: String, width: Int?, height: Int?, durationMs: Long?) {
        val payload = db.one(
            "UPDATE media SET status = 'ready', width = coalesce(?, width), height = coalesce(?, height), duration_ms = coalesce(?, duration_ms) " +
                "WHERE team_id = :team AND id = ? RETURNING id, update_id, message_id, request_id, kind",
            width, height, durationMs, id,
        ) { rs ->
            fun s(i: Int) = rs.getString(i)?.let(::JsonPrimitive) ?: JsonNull
            buildJsonObject {
                put("mediaId", s(1)); put("updateId", s(2)); put("messageId", s(3)); put("requestId", s(4)); put("kind", s(5))
            }
        } ?: return
        bus.publish("media.ready", payload)
    }

    private fun failureKey(id: String) = paths.relative(id, "error.txt")

    private fun fail(id: String, reason: String) {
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

    private fun reason(e: Exception): String {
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

    private fun audio(media: Row): Measured {
        val duration = if (tools.available) {
            runCatching { paths.store.local(paths.originalKey(media.id, media.mime)) { tools.probe(it).durationMs } }.getOrNull()
        } else {
            null
        }
        return Measured(emptyList(), null, null, duration)
    }

    private fun video(media: Row): Measured = withFiles(media) { source, work -> video(media, source, work) }

    private fun video(media: Row, source: Path, work: Path): Measured {
        val probe = tools.probe(source)
        if ((probe.width ?: 0).toLong() * (probe.height ?: 0).toLong() > MAX_PIXELS) {
            throw IllegalStateException("the video is too large: at most $MAX_PIXELS pixels a frame")
        }
        val files = mutableListOf<Produced>()
        val poster = work.resolve("poster.jpg")
        var wrote = false
        for (seek in listOf(FfmpegTools.posterSeconds(probe.durationMs), 0.0)) {
            tools.ffmpeg(listOf("-y", "-ss", FfmpegTools.js(seek), "-i", source.toString(), "-frames:v", "1", "-an", "-q:v", "3", "-f", "image2", poster.toString()))
            if (Files.isRegularFile(poster) && Files.size(poster) > 0) { wrote = true; break }
        }
        if (!wrote) throw IllegalStateException("ffmpeg produced no poster frame from this video")
        val posterDims = runCatching { javax.imageio.ImageIO.read(poster.toFile())?.let { it.width to it.height } }.getOrNull()
        files += Produced("poster", posterDims?.first ?: probe.width, posterDims?.second ?: probe.height, "poster.jpg", Files.size(poster))
        // One that plays as uploaded is ready now; its playback copy is made after ([tick]).
        if (!FfmpegTools.webPlayable(media.mime, probe)) files += playbackCopy(source, work)
        return Measured(files, probe.width ?: posterDims?.first, probe.height ?: posterDims?.second, probe.durationMs)
    }

    /** Whether [media]'s original is over [largeBytes], so it is measured from a link and never fetched whole. */
    private fun isLarge(media: Row): Boolean = (paths.store.size(paths.originalKey(media.id, media.mime)) ?: 0L) > largeBytes

    /**
     * A large original ([largeBytes]): ffmpeg reads it where it lies, from a presigned link (or the
     * file itself on disk), only the ranges it needs. A video gets a poster when one can be made and
     * never a playback copy: it plays from its original, through the media edge where there is one.
     * A picture gets no thumbnails; a sound only its length. Nothing here fails the media: a large
     * file that can't be measured is still ready, shown as a file of its kind.
     */
    private fun large(media: Row): Measured {
        if (!tools.available) return Measured(emptyList(), null, null, null)
        val key = paths.originalKey(media.id, media.mime)
        val link = paths.store.readLink(key, LARGE_LINK_TTL)
        return if (link != null) {
            large(media, link)
        } else {
            paths.store.local(key) { file -> large(media, file.toString()) } ?: throw IllegalStateException("the original file is missing")
        }
    }

    private fun large(media: Row, source: String): Measured {
        val probe = runCatching { tools.probe(source) }.getOrNull() ?: return Measured(emptyList(), null, null, null)
        if (media.kind != "video") {
            return if (media.kind == "audio") Measured(emptyList(), null, null, probe.durationMs) else Measured(emptyList(), probe.width, probe.height, null)
        }
        val work = paths.workRoot.resolve(media.id)
        work.toFile().deleteRecursively()
        Files.createDirectories(work)
        try {
            val poster = work.resolve("poster.jpg")
            for (seek in listOf(FfmpegTools.posterSeconds(probe.durationMs), 0.0)) {
                runCatching {
                    tools.ffmpeg(listOf("-y", "-ss", FfmpegTools.js(seek), "-i", source, "-frames:v", "1", "-an", "-q:v", "3", "-f", "image2", poster.toString()))
                }
                if (Files.isRegularFile(poster) && Files.size(poster) > 0) break
            }
            val files = if (Files.isRegularFile(poster) && Files.size(poster) > 0) {
                val dims = runCatching { javax.imageio.ImageIO.read(poster.toFile())?.let { it.width to it.height } }.getOrNull()
                val made = Produced("poster", dims?.first ?: probe.width, dims?.second ?: probe.height, "poster.jpg", Files.size(poster))
                paths.store.put(paths.relative(media.id, made.name), poster, "image/jpeg")
                listOf(made)
            } else {
                emptyList()
            }
            return Measured(files, probe.width, probe.height, probe.durationMs)
        } finally {
            work.toFile().deleteRecursively()
        }
    }

    private fun playbackCopy(source: Path, work: Path): Produced {
        val video = work.resolve(PLAYBACK_NAME)
        tools.ffmpeg(playbackArgs(source, video))
        if (!Files.isRegularFile(video) || Files.size(video) == 0L) throw IllegalStateException("ffmpeg produced no mp4 from this video")
        val transcoded = tools.probe(video)
        return Produced("mp4", transcoded.width, transcoded.height, PLAYBACK_NAME, Files.size(video))
    }

    companion object {
        val THUMB_WIDTHS = listOf(640, 1600)

        /**
         * The playback copy's name. Not `video.mp4`, the full-size transcode older servers made: a
         * new name is a new key, so nothing cached under the old one is mistaken for it.
         */
        const val PLAYBACK_NAME = "playback.mp4"

        /** The playback copy fits in 1280x720, or 720x1280 when the video stands upright. */
        const val PLAYBACK_LONG = 1280
        const val PLAYBACK_SHORT = 720

        /** How long a team with no playback copy to make waits before it is asked again. */
        const val PLAYBACK_IDLE_MS = 60_000L

        /**
         * Scales to fit [PLAYBACK_LONG] by [PLAYBACK_SHORT] either way up, never enlarging, keeping
         * the shape, to even sides (H.264 needs them). ffmpeg has already turned the frames upright.
         */
        val PLAYBACK_SCALE: String = run {
            val f = "min(1,min($PLAYBACK_LONG/max(iw,ih),$PLAYBACK_SHORT/min(iw,ih)))"
            "scale=w='max(2,2*trunc(iw*$f/2))':h='max(2,2*trunc(ih*$f/2))'"
        }

        /**
         * H.264 and AAC in an mp4 with its index first (it starts playing before it has all arrived),
         * at a quality ffmpeg picks (`-crf 23`) but never over 2.5 Mbit/s, so a phone streams it
         * smoothly. `veryfast` keeps a one-thread worker from taking all day.
         */
        fun playbackArgs(source: Path, target: Path): List<String> = listOf(
            "-y", "-i", source.toString(), "-map", "0:v:0", "-map", "0:a?",
            "-c:v", "libx264", "-preset", "veryfast", "-crf", "23", "-maxrate", "2500k", "-bufsize", "5000k", "-pix_fmt", "yuv420p",
            "-vf", PLAYBACK_SCALE, "-c:a", "aac", "-b:a", "128k", "-movflags", "+faststart",
            target.toString(),
        )

        /** A profile picture's side, in pixels (migration 077). */
        const val AVATAR_SIZE = 256

        /** The most pixels a picture (or a video frame) may have: about 50 million, 8K is 33 million. */
        const val MAX_PIXELS = 50_000_000L
        private val CONTENT_TYPES = mapOf("webp" to "image/webp", "jpg" to "image/jpeg", "mp4" to "video/mp4")
        const val WORKER_INTERVAL_MS = 1000L

        /** Most of one team's media queued in one tick. */
        const val BATCH = 50

        /** LARGE_MEDIA_BYTES's default: 2 GiB. */
        const val LARGE_BYTES = 2L * 1024 * 1024 * 1024

        /** How long the link ffmpeg reads a large original from works: long enough for a slow probe and poster. */
        val LARGE_LINK_TTL: java.time.Duration = java.time.Duration.ofHours(1)
    }
}
