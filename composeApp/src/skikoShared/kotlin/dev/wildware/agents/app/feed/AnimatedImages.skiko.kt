package dev.wildware.agents.app.feed

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import coil3.Canvas
import coil3.ComponentRegistry
import coil3.Image
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import okio.buffer
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Image as SkiaImage

/** Skia reads GIFs and animated WebPs frame by frame; Coil has no animated decoder here, so this is it. */
internal actual fun ComponentRegistry.Builder.addAnimatedImageDecoders() {
    add(AnimatedSkiaDecoder.Factory())
}

/** True for a GIF, or a WebP whose header says it has more than one frame. */
internal fun looksAnimated(head: ByteArray): Boolean {
    fun at(i: Int, text: String) = head.size >= i + text.length && text.indices.all { head[i + it] == text[it].code.toByte() }
    if (at(0, "GIF8")) return true
    return at(0, "RIFF") && at(8, "WEBP") && at(12, "VP8X") && head.size > 20 && (head[20].toInt() and 0x02) != 0
}

internal class AnimatedSkiaDecoder(private val result: SourceFetchResult) : Decoder {
    override suspend fun decode(): DecodeResult {
        val bytes = result.source.source().readByteArray()
        val codec = Codec.makeFromData(Data.makeFromBytes(bytes))
        val image = if (codec.frameCount > 1) {
            AnimatedSkiaImage(codec)
        } else {
            Bitmap().also { codec.readPixels(it) }.asImage()
        }
        return DecodeResult(image = image, isSampled = false)
    }

    class Factory : Decoder.Factory {
        override fun create(result: SourceFetchResult, options: Options, imageLoader: ImageLoader): Decoder? {
            val peek = result.source.source().peek()
            peek.request(32)
            val head = peek.buffer.readByteArray(minOf(peek.buffer.size, 32L))
            return if (looksAnimated(head)) AnimatedSkiaDecoder(result) else null
        }
    }
}

/**
 * One frame in memory at a time: the codec decodes the next one into a single reused bitmap when
 * its turn comes. It only ticks inside [play], so a picture that is not on screen does nothing.
 */
internal class AnimatedSkiaImage(private val codec: Codec) : Image, PlayableImage {
    private val bitmap = Bitmap().apply { allocPixels(ImageInfo.makeN32Premul(codec.width, codec.height)) }
    private var decoded = -1
    private var frame = 0

    /** What draw paints. Read while drawing, so a new one repaints the picture. */
    private var current by mutableStateOf(show(0))

    override val width: Int get() = codec.width
    override val height: Int get() = codec.height
    override val size: Long get() = codec.width.toLong() * codec.height * 8
    override val shareable: Boolean get() = false

    override fun draw(canvas: Canvas) {
        canvas.drawImage(current, 0f, 0f)
    }

    private fun show(index: Int): SkiaImage {
        val needs = codec.getFrameInfo(index).requiredFrame
        // Frames build on the one before: reuse the bitmap when it holds what this one needs.
        if (needs >= 0 && needs == decoded) codec.readPixels(bitmap, index, decoded) else codec.readPixels(bitmap, index)
        decoded = index
        return SkiaImage.makeFromBitmap(bitmap)
    }

    override suspend fun play() {
        while (coroutineContext.isActive) {
            val shown = frame
            val wait = codec.getFrameInfo(shown).duration
            // Browsers treat 0 and 10 ms frames as 100 ms; so does this.
            delay(if (wait < 20) 100L else wait.toLong())
            val next = (shown + 1) % codec.frameCount
            val picture = withContext(Dispatchers.Default) { show(next) }
            frame = next
            current = picture
        }
    }
}
