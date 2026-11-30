package dev.wildware.agents

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseeko
import platform.posix.ftello
import platform.posix.fwrite
import platform.posix.rename

/** A file on the iPhone's disk at [path], read a piece at a time: one waiting in the outbox, or one picked in the app. */
class IosFileSource(val path: String, override val size: Long) : FileSource {
    override suspend fun read(offset: Long, length: Int): ByteArray = withContext(Dispatchers.IO) { readRange(path, offset, length) }

    companion object {
        /** The file at [path], or null when there is none. */
        fun at(path: String): IosFileSource? = fileSizeAt(path)?.let { IosFileSource(path, it) }
    }
}

/**
 * A file in the outbox's folder, to send with [DashboardClient.deliver]: it is read a piece at a
 * time, so a big one is never held whole. Null when the file is gone.
 */
fun fileAttachment(filename: String, mimeType: String, path: String): Attachment? =
    IosFileSource.at(path)?.let { Attachment(filename, mimeType, it) }

/** The size of the file at [path], or null when there is none. */
@OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)
internal fun fileSizeAt(path: String): Long? {
    val file = fopen(path, "rb") ?: return null
    try {
        if (fseeko(file, 0.convert(), SEEK_END) != 0) return null
        val size: Long = ftello(file).convert()
        return size.takeIf { it >= 0 }
    } finally {
        fclose(file)
    }
}

/**
 * Copies [source] to [path] a piece at a time, through a temporary file and a rename, so a crash
 * or a full disk never leaves half a file there.
 */
@OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)
suspend fun writeFileFrom(path: String, source: FileSource): Unit = withContext<Unit>(Dispatchers.IO) {
    val temp = "$path.part"
    val file = fopen(temp, "wb") ?: throw IllegalStateException("Can't write the file.")
    var closed = false
    try {
        source.copyTo { piece ->
            val wrote: Long = piece.usePinned { fwrite(it.addressOf(0), 1.convert(), piece.size.convert(), file) }.convert()
            if (wrote != piece.size.toLong()) throw IllegalStateException("The phone is out of space.")
        }
        closed = true
        if (fclose(file) != 0) throw IllegalStateException("The phone is out of space.")
        if (rename(temp, path) != 0) throw IllegalStateException("Can't write the file.")
    } catch (failed: Throwable) {
        if (!closed) fclose(file)
        platform.posix.remove(temp)
        throw failed
    }
}

@OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)
private fun readRange(path: String, offset: Long, length: Int): ByteArray {
    val out = ByteArray(length)
    if (length == 0) return out
    val file = fopen(path, "rb") ?: throw IllegalStateException("Can't open the file.")
    try {
        if (fseeko(file, offset.convert(), SEEK_SET) != 0) throw IllegalStateException("Can't read the file.")
        val read: Long = out.usePinned { fread(it.addressOf(0), 1.convert(), length.convert(), file) }.convert()
        return if (read == length.toLong()) out else out.copyOf(read.toInt())
    } finally {
        fclose(file)
    }
}
