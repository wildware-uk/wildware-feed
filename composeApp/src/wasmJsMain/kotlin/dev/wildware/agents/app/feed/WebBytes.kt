package dev.wildware.agents.app.feed

import dev.wildware.agents.FileSource
import kotlinx.coroutines.await
import org.khronos.webgl.ArrayBuffer
import org.w3c.files.Blob
import kotlin.js.Promise

private fun arrayBufferOf(blob: Blob): Promise<ArrayBuffer> = js("blob.arrayBuffer()")

/** The bytes as a string of one char per byte: one copy across to Kotlin, much faster than byte by byte. */
private fun binaryString(buffer: ArrayBuffer): String = js(
    """{
    const b = new Uint8Array(buffer);
    const step = 0x8000;
    let s = '';
    for (let i = 0; i < b.length; i += step) s += String.fromCharCode.apply(null, b.subarray(i, i + step));
    return s;
}""",
)

/** A file or blob's bytes. */
internal suspend fun Blob.readBytes(): ByteArray {
    val text = binaryString(arrayBufferOf(this).await())
    return ByteArray(text.length) { text[it].code.toByte() }
}

private fun blobSize(blob: Blob): Double = js("blob.size")

private fun sliceOf(blob: Blob, start: Double, end: Double): Blob = js("blob.slice(start, end)")

/**
 * A browser File, read a slice at a time, so a big one never has to fit in memory. It lasts only
 * while the page is open: after a reload a file waiting to go up is gone.
 */
class BlobSource(private val blob: Blob) : FileSource {
    override val size: Long = blobSize(blob).toLong()

    override suspend fun read(offset: Long, length: Int): ByteArray =
        sliceOf(blob, offset.toDouble(), (offset + length).toDouble()).readBytes()
}
