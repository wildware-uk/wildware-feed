package dev.wildware.agents.app.feed

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import coil3.Canvas
import coil3.ComponentRegistry
import coil3.Image
import coil3.ImageLoader
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.decode.SkiaImageDecoder
import coil3.fetch.SourceFetchResult
import coil3.request.ImageRequest
import coil3.request.Options
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Image as SkiaImage

/** Skia reads GIFs and animated WebPs frame by frame; Coil has no animated decoder here, so this is it. */
internal actual fun ComponentRegistry.Builder.addAnimatedImageDecoders() {
    add(AnimatedSkiaDecoder.Factory())
}

internal actual fun ImageRequest.Builder.stillOnly() {
    decoderFactory(SkiaImageDecoder.Factory())
    memoryCacheKeyExtra("still", "1")
}

/** True for a GIF, or a WebP whose header says it has more than one frame. */
internal fun looksAnimated(head: ByteArray): Boolean {
    fun at(i: Int, text: String) = head.size >= i + text.length && text.indices.all { head[i + it] == text[it].code.toByte() }
    if (at(0, "GIF8")) return true
    return at(0, "RIFF") && at(8, "WEBP") && at(12, "VP8X") && head.size > 20 && (head[20].toInt() and 0x02) != 0
}

internal class AnimatedSkiaDecoder(private val result: SourceFetchResult) : Decoder {
    /** Null (so the still decoder takes over) for a one-frame file, or one that won't open. */
    override suspend fun decode(): DecodeResult? {
        val image = try {
            // Peek, so a null answer leaves the bytes for the still decoder.
            val bytes = result.source.source().peek().readByteArray()
            val codec = Codec.makeFromData(Data.makeFromBytes(bytes))
            // Big ones go to the still decoder, which scales them down; every frame here is full size.
            if (codec.frameCount <= 1 || codec.width.toLong() * codec.height > 4_000_000) return null
            AnimatedSkiaImage(codec)
        } catch (failed: CancellationException) {
            throw failed
        } catch (failed: Throwable) {
            return null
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
 * its turn comes. It only ticks inside [play], on the frame clock, so a picture that is not on
 * screen, or not being drawn, does nothing. A damaged frame stops it on the last good one.
 */
internal class AnimatedSkiaImage(private val codec: Codec) : Image, PlayableImage {
    private val bitmap = Bitmap().apply { allocPixels(ImageInfo.makeN32Premul(codec.width, codec.height)) }
    /** How long each frame stays, in milliseconds. Browsers treat 0 and 10 ms as 100 ms; so does this. */
    private val waits = LongArray(codec.frameCount) { codec.getFrameInfo(it).duration.let { ms -> if (ms < 20) 100L else ms.toLong() } }
    private val paint = Paint()
    private var decoded = -1
    private var frame = 0

    /** What draw paints. Read while drawing, so a new one repaints the picture. */
    private var current by mutableStateOf(show(0))
    // Pictures are closed a frame late, so one being drawn right now is never freed under it.
    private var lastShown: SkiaImage? = null
    private var retired: SkiaImage? = null

    override val width: Int get() = codec.width
    override val height: Int get() = codec.height
    override val size: Long get() = codec.width.toLong() * codec.height * 8
    override val shareable: Boolean get() = false

    override fun draw(canvas: Canvas) {
        val picture = current
        val area = Rect.makeWH(width.toFloat(), height.toFloat())
        canvas.drawImageRect(picture, area, area, SamplingMode.LINEAR, paint, true)
    }

    private fun show(index: Int): SkiaImage {
        val needs = codec.getFrameInfo(index).requiredFrame
        // Frames build on the one before: reuse the bitmap when it holds what this one needs.
        if (needs >= 0 && needs == decoded) codec.readPixels(bitmap, index, decoded) else codec.readPixels(bitmap, index)
        decoded = index
        return SkiaImage.makeFromBitmap(bitmap)
    }

    override suspend fun play() {
        try {
            var loops = 0
            while (true) {
                // Wait out the frame's own time, then take one tick of the frame clock to swap it in:
                // the window redraws once per picture frame, not at the display's rate.
                delay(waits[frame])
                withFrameNanos { }
                var next = frame + 1
                if (next >= codec.frameCount) {
                    // The file says how many times to go round: -1 is for ever.
                    loops++
                    if (codec.repetitionCount in 0 until loops) return
                    next = 0
                }
                val picture = try {
                    withContext(Dispatchers.Default) { show(next) }
                } catch (failed: CancellationException) {
                    throw failed
                } catch (failed: Throwable) {
                    // A damaged frame: stay on the last good one.
                    return
                }
                frame = next
                val old = current
                current = picture
                retired?.close()
                retired = lastShown
                lastShown = old
            }
        } finally {
            // Never `current`: it is still on screen.
            retired?.close()
            lastShown?.close()
            retired = null
            lastShown = null
        }
    }
}
