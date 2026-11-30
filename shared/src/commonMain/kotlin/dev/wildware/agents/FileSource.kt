package dev.wildware.agents

/**
 * A file's contents, read a piece at a time, so a big one is never held whole: a file on disk, a
 * picked document, a browser's File, or bytes already in memory ([BytesSource]). [size] is its
 * length in bytes and never changes.
 */
interface FileSource {
    val size: Long

    /** [length] bytes from [offset]; fewer only where the file ends. */
    suspend fun read(offset: Long, length: Int): ByteArray
}

/** A file held whole in memory: a pasted picture, a small pick, a test's bytes. */
class BytesSource(val bytes: ByteArray) : FileSource {
    override val size: Long get() = bytes.size.toLong()

    override suspend fun read(offset: Long, length: Int): ByteArray {
        val from = offset.coerceIn(0, size).toInt()
        val to = (offset + length).coerceIn(0, size).toInt()
        return if (from == 0 && to == bytes.size) bytes else bytes.copyOfRange(from, to)
    }
}

/** The whole file at once: only for one small enough to hold ([DirectUpload.ThresholdBytes] and under). */
suspend fun FileSource.readAll(): ByteArray {
    if (this is BytesSource) return bytes
    require(size <= Int.MAX_VALUE) { "A file this big can't be read whole." }
    val all = read(0, size.toInt())
    if (all.size.toLong() != size) throw IllegalStateException("The file changed while it was being read.")
    return all
}

/**
 * Hands [source] over a piece at a time to [write], [chunk] bytes each: how a storage copies a big
 * file in without holding it whole. Throws when the file turns out shorter than it said.
 */
suspend fun FileSource.copyTo(chunk: Int = CopyChunk, write: suspend (ByteArray) -> Unit) {
    var at = 0L
    while (at < size) {
        val piece = read(at, minOf(chunk.toLong(), size - at).toInt())
        if (piece.isEmpty()) throw IllegalStateException("The file ended before its size.")
        write(piece)
        at += piece.size
    }
}

/** How much of a file is copied at a time. */
const val CopyChunk: Int = 1 shl 20
