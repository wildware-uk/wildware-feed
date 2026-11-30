package dev.wildware.feed.server.media

import dev.wildware.feed.server.auth.Tokens
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.db.Ulid
import dev.wildware.feed.server.http.Wire
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import java.time.Duration

/** A large upload's "complete" found parts that never arrived: send [missing] and complete again. */
class PartsMissing(val missing: List<Int>) : RuntimeException(
    "parts ${missing.take(20).joinToString(", ")}${if (missing.size > 20) " and ${missing.size - 20} more" else ""} have not arrived. " +
        "PUT them to their part links (ask for fresh ones if they expired), then complete again.",
)

/**
 * Large files that go straight from the uploader to the bucket in parts (migration 085), past
 * Cloudflare's 100 MB request limit and the server: an S3 multipart upload behind presigned part
 * links (docs/HOSTING.md, "Large uploads"; spec/07 §3c).
 *
 * 1. [start] checks the name, type and size, makes the media row with the declared size (so it
 *    counts against the team's storage at once, as an agent's reservation does), starts the upload
 *    in the bucket and hands out a token and the first links.
 * 2. The uploader PUTs each part to its link, asking [parts] for more links and [status] for which
 *    parts have arrived (to carry on after a restart).
 * 3. [complete] joins the parts, checks the object's real size against the declared one, the
 *    storage again, and the first bytes against the declared type; then the media row is filled in
 *    and derived as any other.
 *
 * Only with a bucket ([s3]); without one [start] answers `not_supported` and uploads go the old way.
 * The old path (`PUT /api/upload/<token>`, `POST /api/media`) is untouched.
 */
class MultipartUploads(
    private val db: Database,
    private val uploads: Uploads,
    private val s3: S3Client?,
    private val tokenSecret: String,
    /** This work's team's address, where the upload links point. */
    private val baseUrl: () -> String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** The smallest part size handed out ([DEFAULT_PART_SIZE]); tests make it S3's least, 5 MiB, to keep files small. */
    internal var minPartSize: Long = DEFAULT_PART_SIZE
        set(value) {
            require(value >= S3_MIN_PART) { "a part must be at least $S3_MIN_PART bytes" }
            field = value
        }

    /** Refuses bytes that would take the team past its storage (docs/HOSTING.md §7). Set by the app. */
    @Volatile var checkStorage: (Long) -> Unit = {}

    /** Who starts an upload: an agent (its id) or a person in the apps (`human`). */
    data class Uploader(val agentId: String?) {
        val author: String get() = agentId?.let { "agent:$it" } ?: "human"
    }

    data class PartLink(val number: Int, val url: String)

    data class Grant(
        val mediaId: String,
        val uploadUrl: String,
        val partSize: Long,
        val partCount: Int,
        val bytes: Long,
        val expiresAt: Long,
        val parts: List<PartLink>,
        val partsExpireAt: Long,
    )

    data class Status(
        val mediaId: String,
        val complete: Boolean,
        val partSize: Long,
        val partCount: Int,
        val bytes: Long,
        val expiresAt: Long,
        val uploaded: List<S3Client.Part>,
    )

    private class Row(
        val id: String, val mediaId: String, val uploadId: String, val key: String, val partSize: Long, val partCount: Int,
        val bytes: Long, val createdAt: Long, val expiresAt: Long, val completedAt: Long?,
    )

    /** Whether this server can take large uploads at all: only with a bucket. */
    val available: Boolean get() = s3 != null

    private fun bucket(): S3Client = s3 ?: throw MediaError(
        "not_supported",
        "this dashboard keeps files on its own disk, not in a bucket, so large uploads go through PUT /api/upload or POST /api/media instead",
    )

    /** The part size for a file of [bytes]: [minPartSize], or more when it would need over 10,000 parts, in whole MiB. */
    fun partSizeFor(bytes: Long): Long {
        val least = (bytes + MAX_PARTS - 1) / MAX_PARTS
        val mib = 1024L * 1024
        return maxOf(minPartSize, (least + mib - 1) / mib * mib)
    }

    /** Starts a large upload: the media row, the bucket's upload, and the first [BATCH] part links. */
    fun start(uploader: Uploader, filename: String, rawMime: String, bytes: Long): Grant {
        val s3 = bucket()
        val now = clock()
        val name = uploads.checkFilename(filename)
        val mime = Mime.canonical(rawMime)
        val kind = uploads.kindOrRefuse(mime)
        if (bytes < 1) throw MediaError("invalid_argument", "bytes must be the whole number of bytes the file has, and at least 1")
        if (bytes > MAX_BYTES) throw MediaError("too_large", "a file may be at most $MAX_BYTES bytes (5 TB, the bucket's largest object); this one declares $bytes")
        if (uploader.agentId != null) {
            db.one("SELECT 1 FROM agents WHERE team_id = :team AND id = ?", uploader.agentId) { 1 }
                ?: throw MediaError("not_found", "no such agent: ${uploader.agentId}")
        }
        val partSize = partSizeFor(bytes)
        val partCount = ((bytes + partSize - 1) / partSize).toInt()
        val mediaId = Ulid.next(now)
        val id = Ulid.next(now)
        val key = uploads.paths.originalKey(mediaId, mime)
        db.transaction { _ ->
            // Checked and counted in one transaction, so two uploads can't both take the last bytes.
            checkStorage(bytes)
            uploads.insertMedia(mediaId, uploader.agentId, uploader.author, kind, mime, bytes, uploads.keptName(kind, name), now)
        }
        val uploadId = try {
            io { s3.createMultipartUpload(key, mime) }
        } catch (e: Exception) {
            db.update("DELETE FROM media WHERE team_id = :team AND id = ? AND sha256 = ''", mediaId)
            throw e
        }
        val expiresAt = now + IDLE_MS
        db.update(
            "INSERT INTO multipart_uploads (team_id, id, media_id, upload_id, object_key, part_size, part_count, bytes, created_at, expires_at) " +
                "VALUES (:team, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            id, mediaId, uploadId, key, partSize, partCount, bytes, now, expiresAt,
        )
        val links = links(s3, key, uploadId, 1, minOf(BATCH, partCount))
        return Grant(mediaId, uploadUrl(id), partSize, partCount, bytes, expiresAt, links, now + PART_LINK_TTL.toMillis())
    }

    /** Where the uploader asks for links, status and completion: `<team address>/api/upload/<token>`. */
    private fun uploadUrl(id: String) = "${baseUrl()}/api/upload/${Tokens.signMultipart(id, tokenSecret)}"

    private fun links(s3: S3Client, key: String, uploadId: String, from: Int, count: Int): List<PartLink> =
        (from until from + count).map { n ->
            PartLink(n, s3.presign("PUT", key, PART_LINK_TTL, listOf("partNumber" to n.toString(), "uploadId" to uploadId)))
        }

    private fun row(token: String): Row {
        val id = Tokens.verifyMultipart(token, tokenSecret) ?: throw rejected()
        return db.one(
            "SELECT id, media_id, upload_id, object_key, part_size, part_count, bytes, created_at, expires_at, completed_at FROM multipart_uploads WHERE team_id = :team AND id = ?",
            id,
        ) { rs ->
            Row(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5), rs.getInt(6), rs.getLong(7), rs.getLong(8), rs.getLong(9),
                rs.getLong(10).let { v -> if (rs.wasNull()) null else v },
            )
        } ?: throw rejected()
    }

    /** An open upload's row, or a refusal when it was completed, or ran out of time. */
    private fun open(token: String): Row {
        val row = row(token)
        if (row.completedAt != null) throw MediaError("conflict", "this upload is already complete: its media id is ${row.mediaId}")
        if (row.expiresAt <= clock()) throw rejected()
        return row
    }

    /** Uploading keeps an upload alive: a day from now, but never past [MAX_LIFETIME_MS] from its start. */
    private fun touch(row: Row): Long {
        val until = minOf(clock() + IDLE_MS, row.createdAt + MAX_LIFETIME_MS)
        if (until > row.expiresAt) db.update("UPDATE multipart_uploads SET expires_at = ? WHERE team_id = :team AND id = ?", until, row.id)
        return maxOf(until, row.expiresAt)
    }

    /** Which parts have arrived, to carry on after a restart. A completed upload answers with none. */
    fun status(token: String): Status {
        val row = row(token)
        if (row.completedAt != null) return Status(row.mediaId, true, row.partSize, row.partCount, row.bytes, row.expiresAt, emptyList())
        if (row.expiresAt <= clock()) throw rejected()
        val parts = io { bucket().listParts(row.key, row.uploadId) } ?: throw rejected()
        val expiresAt = touch(row)
        return Status(row.mediaId, false, row.partSize, row.partCount, row.bytes, expiresAt, parts.filter { it.number in 1..row.partCount })
    }

    /** Links for parts [from] to [from] + [count] - 1 (at most [BATCH]), and when they stop working. */
    fun parts(token: String, from: Int, count: Int): Pair<List<PartLink>, Long> {
        val row = open(token)
        if (from < 1 || from > row.partCount) throw MediaError("invalid_argument", "from must be a part number from 1 to ${row.partCount}")
        if (count < 1 || count > BATCH) throw MediaError("invalid_argument", "count must be from 1 to $BATCH")
        touch(row)
        val links = links(bucket(), row.key, row.uploadId, from, minOf(count, row.partCount - from + 1))
        return links to clock() + PART_LINK_TTL.toMillis()
    }

    /**
     * Joins the parts into the file. Every part from 1 to the count must have arrived; the joined
     * object must be exactly the declared size; the team must still have room; and a picture, video
     * or sound must really be the type it was declared as. Any of those failing but the first throws
     * the upload away. Asking again once it is complete answers the same.
     */
    suspend fun complete(token: String): Uploads.Stored {
        val row = row(token)
        if (row.completedAt != null) return stored(row.mediaId)
        if (row.expiresAt <= clock()) throw rejected()
        val s3 = bucket()
        val listed = s3.listParts(row.key, row.uploadId)
        if (listed == null) {
            // Gone from the bucket: another "complete" may have just finished it.
            return row(token).takeIf { it.completedAt != null }?.let { stored(it.mediaId) } ?: throw rejected()
        }
        val byNumber = listed.associateBy { it.number }
        val missing = (1..row.partCount).filter { it !in byNumber }
        if (missing.isNotEmpty()) throw PartsMissing(missing)
        val joined = try {
            s3.completeMultipartUpload(row.key, row.uploadId, (1..row.partCount).map { byNumber.getValue(it) })
        } catch (e: S3Exception) {
            // A part smaller than S3 allows (all but the last must be 5 MiB or more) can't be joined.
            if (e.code == "EntityTooSmall" || e.code == "InvalidPart" || e.code == "InvalidPartOrder") {
                discard(row)
                throw MediaError("size_mismatch", "the parts don't add up to the file that was declared (${e.code}); start the upload again")
            }
            if (e.code == "NoSuchUpload") return row(token).takeIf { it.completedAt != null }?.let { stored(it.mediaId) } ?: throw rejected()
            throw e
        }
        val head = s3.headObject(row.key) ?: throw MediaError("not_found", "the joined file is missing from the bucket")
        if (head.size != row.bytes) {
            discard(row)
            throw MediaError("size_mismatch", "the file that arrived is ${head.size} bytes, but ${row.bytes} were declared. It was thrown away: start the upload again with the real size.")
        }
        val media = db.one("SELECT kind, mime, bytes FROM media WHERE team_id = :team AND id = ?", row.mediaId) {
            Triple(it.getString(1), it.getString(2), it.getLong(3))
        } ?: run {
            discard(row)
            throw MediaError("not_found", "the media this upload was for is gone")
        }
        val (kind, mime, counted) = media
        try {
            db.transaction { _ -> checkStorage(maxOf(0, head.size - counted)) }
        } catch (e: Throwable) {
            discard(row)
            throw e
        }
        if (kind != "file") {
            val headBytes = uploads.paths.store.read(row.key, 0, Mime.SNIFF_BYTES.toLong())?.use { it.readNBytes(Mime.SNIFF_BYTES) } ?: ByteArray(0)
            val sniffed = Mime.sniff(headBytes)
            if (sniffed == null || !Mime.isAllowed(sniffed) || sniffed != mime) {
                discard(row)
                val what = if (sniffed != null) Wire.encode(JsonPrimitive(sniffed)) else "of no recognised type"
                throw MediaError(
                    "unsupported_type",
                    "these bytes are $what, and this upload was started for $mime. The declared type must match the actual bytes; " +
                        "SVG and anything off the allowlist is never accepted.",
                )
            }
        }
        val now = clock()
        // No SHA-256 of a file that never passed through here: the bucket's own tag stands in for it.
        val tag = "s3-etag:${(joined ?: head.etag ?: row.uploadId).trim('"')}"
        db.transaction { _ ->
            // The hour an unattached file is kept starts when it lands, not when its upload began.
            db.update("UPDATE media SET bytes = ?, sha256 = ?, created_at = ? WHERE team_id = :team AND id = ?", head.size, tag, now, row.mediaId)
            db.update("UPDATE multipart_uploads SET completed_at = ?, expires_at = ? WHERE team_id = :team AND id = ?", now, now + COMPLETED_KEEP_MS, row.id)
        }
        dev.wildware.feed.server.Telemetry.uploaded(kind, head.size)
        return stored(row.mediaId)
    }

    private fun stored(mediaId: String): Uploads.Stored {
        val view = uploads.mediaView(mediaId) ?: throw MediaError("not_found", "the media this upload was for is gone")
        fun s(k: String) = (view[k] as JsonPrimitive).content
        return Uploads.Stored(view, mediaId, s("kind"), s("mime"), s("bytes").toLong(), s("sha256"), s("status"), false)
    }

    /** Throws an open upload away: its parts in the bucket, its media row (still empty), its row. */
    fun abort(token: String) {
        val row = open(token)
        discard(row)
    }

    private fun discard(row: Row) {
        runCatching { io { bucket().abortMultipartUpload(row.key, row.uploadId) } }
        runCatching { io { bucket().delete(row.key) } }
        db.update("DELETE FROM media WHERE team_id = :team AND id = ? AND update_id IS NULL AND message_id IS NULL AND request_id IS NULL", row.mediaId)
        db.update("DELETE FROM multipart_uploads WHERE team_id = :team AND id = ?", row.id)
    }

    /**
     * This team's sweep: open uploads past their time are aborted, parts, media row and all;
     * completed ones are forgotten a day after (their media stays). At most [SWEEP_BATCH] a run.
     */
    fun sweep(): Int {
        val now = clock()
        val due = db.query(
            "SELECT id, media_id, upload_id, object_key, part_size, part_count, bytes, created_at, expires_at, completed_at FROM multipart_uploads " +
                "WHERE team_id = :team AND expires_at <= ? ORDER BY expires_at LIMIT $SWEEP_BATCH",
            now,
        ) { rs ->
            Row(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5), rs.getInt(6), rs.getLong(7), rs.getLong(8), rs.getLong(9),
                rs.getLong(10).let { v -> if (rs.wasNull()) null else v },
            )
        }
        for (row in due) {
            if (row.completedAt != null) {
                db.update("DELETE FROM multipart_uploads WHERE team_id = :team AND id = ?", row.id)
            } else {
                runCatching { io { bucket().abortMultipartUpload(row.key, row.uploadId) } }
                db.update("DELETE FROM media WHERE team_id = :team AND id = ? AND sha256 = ''", row.mediaId)
                db.update("DELETE FROM multipart_uploads WHERE team_id = :team AND id = ?", row.id)
            }
        }
        return due.size
    }

    /**
     * The bucket's sweep, for every team at once: any multipart upload begun more than
     * [MAX_LIFETIME_MS] and a day ago is aborted, whether or not a row knows it (one whose row was
     * never written, say). A bucket keeps the parts of an upload nobody finished until it is aborted.
     */
    fun sweepBucket(): Int {
        val s3 = s3 ?: return 0
        val now = clock()
        var aborted = 0
        for (upload in io { s3.listMultipartUploads() }) {
            if (abandoned(upload, now)) {
                runCatching { io { s3.abortMultipartUpload(upload.key, upload.uploadId) } }.onSuccess { aborted++ }
            }
        }
        return aborted
    }

    private fun <T> io(block: suspend () -> T): T = runBlocking(kotlinx.coroutines.Dispatchers.IO) { block() }

    private fun rejected() = MediaError(
        "token_rejected",
        "this upload is not open: it may have run out of time, been completed or thrown away, or not be one of ours. Start a new one.",
    )

    companion object {
        /** The part size handed out for files up to about 500 GB: 50 MiB. */
        const val DEFAULT_PART_SIZE = 50L * 1024 * 1024

        /** S3's smallest part (all but the last). */
        const val S3_MIN_PART = 5L * 1024 * 1024

        /** S3's most parts in one upload. */
        const val MAX_PARTS = 10_000L

        /** The largest file: 5 TB, under the bucket's largest object (R2 and S3: 5 TiB). */
        const val MAX_BYTES = 5_000_000_000_000L

        /** The most part links one call hands out. */
        const val BATCH = 100

        /** How long a part link works. A part may take a while on a slow link; a new link is a call away. */
        val PART_LINK_TTL: Duration = Duration.ofHours(6)

        private const val DAY_MS = 24 * 3600_000L

        /** An upload nobody touches for a day is aborted. */
        const val IDLE_MS = DAY_MS

        /** No upload stays open longer than a week, however busy. */
        const val MAX_LIFETIME_MS = 7 * DAY_MS

        /** A completed upload's row is kept a day, so asking to complete it again gets the same answer. */
        const val COMPLETED_KEEP_MS = DAY_MS

        const val SWEEP_BATCH = 100

        /**
         * Whether the bucket's [upload] is older than any upload here may live, by a day. One the
         * bucket gives no start time for (SeaweedFS lists none; R2 and S3 do) is left alone.
         */
        fun abandoned(upload: S3Client.OpenUpload, nowMs: Long): Boolean {
            val started = upload.initiated ?: return false
            return started.toEpochMilli() < nowMs - MAX_LIFETIME_MS - DAY_MS
        }
    }
}
