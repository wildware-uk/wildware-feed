package dev.wildware.agents.app.files

import dev.wildware.agents.FileSource
import dev.wildware.agents.copyTo
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A file on disk read a piece at a time, so a big one is never held whole. [size] is taken when it
 * is made: a file that changes after that fails to send rather than sending something else.
 */
class DiskFileSource(val file: File, override val size: Long = file.length()) : FileSource {
    override suspend fun read(offset: Long, length: Int): ByteArray = withContext(Dispatchers.IO) {
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            val out = ByteArray(length)
            var done = 0
            while (done < length) {
                val n = raf.read(out, done, length - done)
                if (n < 0) break
                done += n
            }
            if (done == length) out else out.copyOf(done)
        }
    }
}

/** [file] to read a piece at a time, or null when there is no such file. */
fun diskSource(file: File): FileSource? = if (file.isFile) DiskFileSource(file) else null

/**
 * Copies [source] to [target] a piece at a time, through a temporary file and a rename, so a crash
 * or a full disk never leaves half a file there.
 */
suspend fun copyToFile(source: FileSource, target: File): Unit = withContext<Unit>(Dispatchers.IO) {
    target.parentFile?.mkdirs()
    val temp = File(target.parentFile, target.name + ".part")
    try {
        temp.outputStream().use { out -> source.copyTo { out.write(it) } }
        if (!temp.renameTo(target)) {
            target.delete()
            if (!temp.renameTo(target)) throw IOException("Couldn't keep ${target.name}.")
        }
    } catch (failed: Throwable) {
        temp.delete()
        throw failed
    }
}
