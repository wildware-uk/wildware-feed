package dev.wildware.agents

import io.ktor.client.HttpClient
import io.ktor.client.plugins.onUpload
import io.ktor.client.plugins.timeout
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Big files go straight from the app to the bucket, in parts, at addresses the dashboard signs.
 * Only the team's storage allowance limits them. Smaller files and pictures for avatars still go
 * up whole through `POST /api/media`.
 */
object DirectUpload {
    /** Files over this go straight to the bucket. */
    const val ThresholdBytes: Long = 8L * 1024 * 1024

    /** Parts going up at once. */
    const val Parallel = 3

    /** The most part addresses one ask gives. */
    const val MaxBatch = 100

    /** Tries for one part before the item waits and tries again later. */
    const val PartTries = 5

    /** The first wait between tries of a part; it doubles, up to [MaxPartWaitMillis]. */
    const val FirstPartWaitMillis = 1_000L
    const val MaxPartWaitMillis = 30_000L

    /** How often a send that is still going says so, keeping its claim on the item. */
    const val KeepMillis = 30_000L

    /**
     * A dashboard that can't take files straight to a bucket gets them whole through `POST /api/media`,
     * read into memory first; past this that is no longer safe, so the file is turned away.
     */
    const val WholeMaxBytes: Long = 100L * 1024 * 1024

    /**
     * A finished upload's media is used again by a retry of its message only this long after: the
     * dashboard clears away media that no card took after an hour.
     */
    const val ReuseMillis: Long = 45L * 60 * 1000
}

/**
 * Where a big file's upload stands, kept in its outbox item so a retry or a restart carries on
 * from the parts already up. [uploadUrl] carries its own key: nothing else is sent to it.
 */
@Serializable
data class OutboxUpload(
    val mediaId: String,
    val uploadUrl: String,
    val partSize: Long,
    val partCount: Int,
    val bytes: Long,
)

/** A part the bucket already holds, as the dashboard lists them. */
@Serializable
data class UploadedPart(@SerialName("part_number") val partNumber: Int, val bytes: Long)

/** Where one part goes: an address the bucket takes it at for a few hours. */
@Serializable
data class PartUrl(@SerialName("part_number") val partNumber: Int, val url: String)

/**
 * How a big file splits into parts: numbered from 1, each [partSize] bytes but the last. Pure, so
 * the sums are easy to check.
 */
data class PartPlan(val bytes: Long, val partSize: Long, val partCount: Int) {
    /** Whether the dashboard's numbers add up: every part has bytes, and none are left over. */
    val isSound: Boolean
        get() = bytes > 0 && partSize > 0 && partSize <= Int.MAX_VALUE && partCount >= 1 &&
            (partCount - 1).toLong() * partSize < bytes && partCount.toLong() * partSize >= bytes

    val parts: IntRange get() = 1..partCount

    fun offset(part: Int): Long = (part - 1).toLong() * partSize

    fun length(part: Int): Int = minOf(partSize, bytes - offset(part)).toInt()

    /** The parts still to send. One the bucket holds counts only when it holds all of it. */
    fun toSend(uploaded: List<UploadedPart>): List<Int> {
        val whole = uploaded.filter { it.partNumber in parts && it.bytes == length(it.partNumber).toLong() }.map { it.partNumber }.toSet()
        return parts.filter { it !in whole }
    }

    /** The bytes already up, for the progress shown. */
    fun sentBytes(uploaded: List<UploadedPart>): Long {
        val left = toSend(uploaded).toSet()
        return parts.filter { it !in left }.sumOf { length(it).toLong() }
    }

    /** The addresses to ask for so [part] can go: from it on, as many as one ask gives, never past the last part. */
    fun batchFor(part: Int, max: Int = DirectUpload.MaxBatch): Pair<Int, Int> = part to minOf(max, partCount - part + 1)
}

/**
 * Puts one part's bytes at the bucket's signed address. It never sends the owner's key. Behind an
 * interface so a phone can later hand parts to a sender that keeps going with the app closed.
 */
fun interface PartSender {
    /** The bucket's HTTP status for the put. Throws when the bucket was never reached. */
    suspend fun put(url: String, bytes: ByteArray): Int

    /** [put], telling [moved] how much of the part has gone so far, where the sender can tell. */
    suspend fun put(url: String, bytes: ByteArray, moved: (Long) -> Unit): Int = put(url, bytes)
}

/**
 * Whether a part can report how far it has got while it goes. That wraps the body, and the bucket's
 * signed address refuses a body that goes out chunked, so it is on only where that is known not to
 * happen. Elsewhere progress moves as each part finishes.
 */
internal expect val partProgress: Boolean

/** Sends parts on [http]: no owner key, and a wait long enough for a slow phone link. */
internal class HttpPartSender(private val http: HttpClient, private val withinPart: Boolean = partProgress) : PartSender {
    override suspend fun put(url: String, bytes: ByteArray): Int = send(url, bytes, null)

    override suspend fun put(url: String, bytes: ByteArray, moved: (Long) -> Unit): Int = send(url, bytes, moved)

    private suspend fun send(url: String, bytes: ByteArray, moved: ((Long) -> Unit)?): Int =
        http.put(url) {
            if (withinPart && moved != null && bytes.size >= ProgressWithinBytes) onUpload { sentNow, _ -> moved(sentNow) }
            timeout {
                connectTimeoutMillis = 30_000
                // Nothing moving for this long is a dead link; a slow one still gets its time.
                socketTimeoutMillis = 120_000
                requestTimeoutMillis = maxOf(10 * 60_000L, bytes.size / SlowestBytesPerMilli)
            }
            setBody(ByteArrayContent(bytes, ContentType.Application.OctetStream))
        }.status.value

    private companion object {
        /** 8 KB a second: slower than that, a part is given up and tried again. */
        const val SlowestBytesPerMilli = 8L

        /** A part smaller than this is gone before its progress would show. */
        const val ProgressWithinBytes = 256 * 1024
    }
}

@Serializable
internal data class UploadStarted(
    @SerialName("media_id") val mediaId: String,
    @SerialName("upload_url") val uploadUrl: String,
    @SerialName("part_size") val partSize: Long,
    @SerialName("part_count") val partCount: Int,
    val bytes: Long,
    val parts: List<PartUrl> = emptyList(),
)

@Serializable
internal data class UploadStatus(
    @SerialName("media_id") val mediaId: String,
    val state: String = "open",
    @SerialName("part_size") val partSize: Long,
    @SerialName("part_count") val partCount: Int,
    val bytes: Long,
    val uploaded: List<UploadedPart> = emptyList(),
)

@Serializable
internal data class PartUrls(val parts: List<PartUrl> = emptyList())

@Serializable
internal data class UploadCompleted(@SerialName("media_id") val mediaId: String)

@Serializable
internal data class PartsMissing(val error: String? = null, val missing: List<Int> = emptyList())

/** A part that would not go up after every try: the item waits, then carries on from the parts that did. */
internal class PartFailed(message: String) : Exception(message)

/**
 * Sends [file] straight to the bucket and answers its media id, or null when this dashboard can't
 * take files that way (it has no bucket, or is older than this): send it whole then.
 *
 * [resume] is where an earlier try got to. [keep] hears where it stands whenever that changes, and
 * every [DirectUpload.KeepMillis] while parts go up, so the caller can keep it and hold its claim;
 * null once there is nothing to carry on from. [sent] hears how many bytes are up.
 */
internal suspend fun DashboardClient.sendDirect(
    file: Attachment,
    resume: OutboxUpload?,
    sent: (Long) -> Unit,
    keep: (OutboxUpload?) -> Unit,
): String? {
    var session: OutboxUpload? = null
    var uploaded = emptyList<UploadedPart>()
    var urls = emptyMap<Int, String>()
    if (resume != null) {
        val status = uploadStatus(resume.uploadUrl)
        val plan = status?.let { PartPlan(it.bytes, it.partSize, it.partCount) }
        when {
            status == null -> keep(null)
            status.state == "complete" -> return status.mediaId
            status.bytes != file.size || plan?.isSound != true -> {
                // The file there is not this one any more: start over.
                abortUpload(resume.uploadUrl)
                keep(null)
            }
            else -> {
                session = resume.copy(partSize = status.partSize, partCount = status.partCount, bytes = status.bytes)
                uploaded = status.uploaded
            }
        }
    }
    if (session == null) {
        val started = startUpload(file) ?: return null
        session = OutboxUpload(started.mediaId, started.uploadUrl, started.partSize, started.partCount, started.bytes)
        urls = started.parts.associate { it.partNumber to it.url }
        if (started.bytes != file.size || !PartPlan(started.bytes, started.partSize, started.partCount).isSound) {
            abortUpload(started.uploadUrl)
            throw DashboardException(500, null, "The dashboard's plan for ${file.filename} doesn't add up.")
        }
        keep(session)
    }
    val plan = PartPlan(session.bytes, session.partSize, session.partCount)
    val run = PartRun(this, session.uploadUrl, plan, file.source, urls, plan.sentBytes(uploaded), sent)
    var todo = plan.toSend(uploaded)
    sent(plan.sentBytes(uploaded))
    val current = session
    coroutineScope {
        // Saying it still goes keeps any other process from taking the item over meanwhile.
        val alive = launch {
            while (true) {
                delay(DirectUpload.KeepMillis)
                keep(current)
            }
        }
        try {
            repeat(CompleteRounds) {
                run.send(todo, file.filename)
                when (val done = completeUpload(current.uploadUrl)) {
                    is Completion.Done -> return@coroutineScope
                    is Completion.Missing -> todo = done.parts.filter { it in plan.parts }.ifEmpty { plan.parts.toList() }
                }
            }
            throw PartFailed("${file.filename} didn't finish going up.")
        } finally {
            alive.cancel()
        }
    }
    return current.mediaId
}

/** Rounds of "send what is missing, then finish" before the item waits and tries again. */
private const val CompleteRounds = 3

/** Sends parts of one file, [DirectUpload.Parallel] at a time, fetching addresses as they are needed. */
private class PartRun(
    private val client: DashboardClient,
    private val uploadUrl: String,
    private val plan: PartPlan,
    private val source: FileSource,
    urls: Map<Int, String>,
    already: Long,
    private val sent: (Long) -> Unit,
) {
    private val urls = urls.toMutableMap()
    private val lock = Mutex()

    /** Whole parts up, and how much of each part now going has gone. Counted from the sender's own threads. */
    private data class Up(val done: Long, val moving: Map<Int, Long> = emptyMap())

    private val up = MutableStateFlow(Up(already))

    private fun report(change: (Up) -> Up) {
        val now = up.updateAndGet(change)
        sent(minOf(now.done + now.moving.values.sum(), plan.bytes))
    }

    suspend fun send(parts: List<Int>, filename: String) {
        if (parts.isEmpty()) return
        val queue = Channel<Int>(Channel.UNLIMITED)
        parts.forEach { queue.trySend(it) }
        queue.close()
        coroutineScope {
            repeat(minOf(DirectUpload.Parallel, parts.size)) {
                launch { for (part in queue) sendPart(part, filename) }
            }
        }
    }

    private suspend fun sendPart(part: Int, filename: String) {
        val bytes = source.read(plan.offset(part), plan.length(part))
        if (bytes.size != plan.length(part)) throw IllegalStateException("$filename changed while it was going up.")
        var tries = 0
        var wait = DirectUpload.FirstPartWaitMillis
        while (true) {
            val status = try {
                client.partSender.put(urlFor(part), bytes) { gone ->
                    report { it.copy(moving = it.moving + (part to minOf(gone, bytes.size.toLong()))) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (status != null && status in 200..299) {
                // A part sent again (the bucket lost it) is not counted twice.
                // A part sent again (the bucket lost it) is not counted past the end.
                report { Up(it.done + bytes.size, it.moving - part) }
                return
            }
            // That try's bytes don't count.
            report { it.copy(moving = it.moving - part) }
            // Its address ran out (they last a few hours): ask for a fresh one.
            if (status == 403) lock.withLock { urls.remove(part) }
            if (++tries >= DirectUpload.PartTries) throw PartFailed("Part of $filename didn't go up.")
            delay(wait)
            wait = minOf(wait * 2, DirectUpload.MaxPartWaitMillis)
        }
    }

    private suspend fun urlFor(part: Int): String = lock.withLock {
        urls[part] ?: run {
            val (from, count) = plan.batchFor(part)
            client.partUrls(uploadUrl, from, count).forEach { urls[it.partNumber] = it.url }
            urls[part] ?: throw PartFailed("The dashboard gave no address for part $part.")
        }
    }
}

internal sealed interface Completion {
    data object Done : Completion
    data class Missing(val parts: List<Int>) : Completion
}

/** `POST api/media/uploads`, or null when the dashboard can't take uploads that way. */
internal suspend fun DashboardClient.startUpload(file: Attachment): UploadStarted? {
    val response = http.post("api/media/uploads") {
        authorise()
        contentType(ContentType.Application.Json)
        setBody(buildJsonObject {
            put("filename", file.filename)
            put("mime", file.mimeType)
            put("bytes", file.size)
        })
    }
    // 501: no bucket. 404 or 405: older than direct uploads.
    if (response.status.value in setOf(404, 405, 501)) return null
    return response.decoded()
}

/** Where an upload stands, or null when it is gone (finished long ago, abandoned, or never known). */
internal suspend fun DashboardClient.uploadStatus(uploadUrl: String): UploadStatus? {
    val response = http.get(uploadUrl)
    if (response.status.value in setOf(403, 404, 410)) return null
    return response.decoded()
}

internal suspend fun DashboardClient.partUrls(uploadUrl: String, from: Int, count: Int): List<PartUrl> =
    http.get("$uploadUrl/parts") {
        parameter("from", from)
        parameter("count", count)
    }.decoded<PartUrls>().parts

/** Finishes the upload. Calling it again after it worked answers the same. */
internal suspend fun DashboardClient.completeUpload(uploadUrl: String): Completion {
    val response = http.post("$uploadUrl/complete") {
        contentType(ContentType.Application.Json)
        setBody(buildJsonObject {})
    }
    if (response.status.value == 409) {
        val missing = runCatching { json.decodeFromString(PartsMissing.serializer(), response.bodyAsText()) }.getOrNull()
        if (missing?.error == "parts_missing") return Completion.Missing(missing.missing)
    }
    response.decoded<UploadCompleted>()
    return Completion.Done
}

/** Lets the bucket drop what went up: the owner took the file back. Best effort. */
internal suspend fun DashboardClient.abortUpload(uploadUrl: String) {
    try {
        http.delete(uploadUrl)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
    }
}
