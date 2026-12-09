package dev.wildware.agents.app

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import dev.wildware.agents.app.feed.AnimatedSkiaDecoder
import dev.wildware.agents.app.feed.PlayableImage
import dev.wildware.agents.app.feed.looksAnimated
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import androidx.compose.runtime.MonotonicFrameClock
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okio.Buffer
import okio.FileSystem
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A 4x4 GIF of two frames, 100 ms each. */
private const val OneFrameGif = "R0lGODdhBAAEAIEAAP8AAAAAAAAAAAAAACwAAAAABAAEAAAICQABCBxIsCCAgAA7"

private const val TwoFrameGif =
    "R0lGODlhBAAEAIEAAP8AAAAAAAAAAAAAACH/C05FVFNDQVBFMi4wAwEAAAAh+QQACgAAACwAAAAABAAEAAAICQABCBxIsCCAgAAh" +
        "+QQBCgABACwAAAAABAAEAIEAAP8AAAAAAAAAAAAICQABCBxIsCCAgAA7"

class AnimatedGifTest {
    private fun fetched(bytes: ByteArray) = SourceFetchResult(
        source = ImageSource(Buffer().write(bytes), FileSystem.SYSTEM),
        mimeType = "image/gif",
        dataSource = coil3.decode.DataSource.NETWORK,
    )

    /** Ticks every 20 ms, as a window's frame clock does while it draws. */
    private val clock = object : MonotonicFrameClock {
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
            kotlinx.coroutines.delay(20)
            return onFrame(System.nanoTime())
        }
    }

    private val gif = Base64.getDecoder().decode(TwoFrameGif)

    @Test
    fun aGifDecodesToAPlayableImage(): Unit = runBlocking {
        val decoder = AnimatedSkiaDecoder.Factory().create(fetched(gif), Options(PlatformContext.INSTANCE), ImageLoader(PlatformContext.INSTANCE))
        assertNotNull(decoder)
        val image = decoder.decode()!!.image
        assertEquals(4, image.width)
        assertIs<PlayableImage>(image)
    }

    @Test
    fun aOneFrameGifIsLeftToTheStillDecoder(): Unit = runBlocking {
        val still = Base64.getDecoder().decode(OneFrameGif)
        val decoder = AnimatedSkiaDecoder.Factory().create(fetched(still), Options(PlatformContext.INSTANCE), ImageLoader(PlatformContext.INSTANCE))!!
        assertNull(decoder.decode(), "one frame: null, so Coil's normal decoder shows it")
    }

    @Test
    fun aDamagedGifDoesNotCrash(): Unit = runBlocking {
        // The second frame is cut short: either it won't open, or playing stops on the first frame.
        val cut = gif.copyOf(gif.size - 20)
        val decoder = AnimatedSkiaDecoder.Factory().create(fetched(cut), Options(PlatformContext.INSTANCE), ImageLoader(PlatformContext.INSTANCE))!!
        val image = decoder.decode()?.image as? PlayableImage
        if (image != null) withContext(clock) { withTimeout(2000) { withContext(clock) { image.play() } } }
    }

    @Test
    fun aStillPictureIsLeftToTheStillDecoder() {
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)
        assertFalse(looksAnimated(png))
        assertNull(AnimatedSkiaDecoder.Factory().create(fetched(png), Options(PlatformContext.INSTANCE), ImageLoader(PlatformContext.INSTANCE)))
        assertTrue(looksAnimated(gif))
    }

    @Test
    fun playingStopsWhenCancelled(): Unit = runBlocking {
        val decoder = AnimatedSkiaDecoder.Factory().create(fetched(gif), Options(PlatformContext.INSTANCE), ImageLoader(PlatformContext.INSTANCE))!!
        val image = decoder.decode()!!.image as PlayableImage
        val job = launch(start = CoroutineStart.UNDISPATCHED) { withContext(clock) { image.play() } }
        kotlinx.coroutines.delay(350)
        assertTrue(job.isActive)
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
    }
}
