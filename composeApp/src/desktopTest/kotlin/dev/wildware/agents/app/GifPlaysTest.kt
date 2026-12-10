package dev.wildware.agents.app

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runComposeUiTest
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.feed.Attachment
import dev.wildware.agents.app.feed.FakeFeed
import dev.wildware.agents.app.feed.FeedUi
import dev.wildware.agents.app.feed.LocalFeedUi
import dev.wildware.agents.app.feed.MediaGrid
import dev.wildware.agents.app.feed.PlayableImage
import dev.wildware.agents.app.feed.ScreenPreview
import dev.wildware.agents.app.feed.agentsImageLoader
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageTypeSpecifier
import javax.imageio.metadata.IIOMetadataNode
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

/**
 * A GIF an agent posts plays on the desktop: fetched as itself, decoded frame by frame by the
 * app's own image loader, and moving on screen. The GIF is shaped like a game clip: 640 x 360,
 * looping for ever, 30 ms a frame.
 */
@OptIn(ExperimentalTestApi::class, DelicateCoilApi::class)
class GifPlaysTest {
    private val colours = listOf(0xD03030, 0x3050D0, 0x30B040, 0xE0C020)
    private val gif = gameClip(640, 360, frames = 16)

    /** The app's image loader, with a network that answers every address with [bytes] as a GIF. */
    private fun loaderServing(bytes: ByteArray) = agentsImageLoader(
        PlatformContext.INSTANCE,
        { MockEngine { respond(bytes, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/gif")) } },
        cacheDir = null,
    )

    @AfterTest
    fun forgetLoader() = SingletonImageLoader.reset()

    @Test
    fun aGameClipLoadsAsAPictureThatPlays(): Unit = runBlocking {
        val result = loaderServing(gif).execute(ImageRequest.Builder(PlatformContext.INSTANCE).data("https://dash.test/media/clip/original").build())
        val image = assertIs<SuccessResult>(result).image
        assertIs<PlayableImage>(image)
        assertEquals(640 to 360, image.width to image.height)
    }

    /** Set REAL_GIFS to a folder of GIFs to check real ones the same way; nothing runs without it. */
    @Test
    fun realGifsLoadAsPicturesThatPlay(): Unit = runBlocking {
        val folder = System.getenv("REAL_GIFS")?.let(::File) ?: return@runBlocking
        folder.listFiles { f -> f.name.endsWith(".gif") }.orEmpty().forEach { file ->
            val result = loaderServing(file.readBytes()).execute(ImageRequest.Builder(PlatformContext.INSTANCE).data("https://dash.test/media/${file.name}/original").build())
            val image = assertIs<SuccessResult>(result, file.name).image
            assertIs<PlayableImage>(image, file.name)
            println("${file.name}: ${image.width} x ${image.height}, plays")
        }
    }

    @Test
    fun aGifOnItsOwnOnACardMoves() = runComposeUiTest {
        SingletonImageLoader.setUnsafe(loaderServing(gif))
        val ui = FeedUi(ScreenPreview(), mutableStateOf(FakeFeed.state)) {}
        val clip = Attachment("clip.gif", "clip.gif", 16 / 9f, url = "https://dash.test/media/clip/original")
        setContent { CompositionLocalProvider(LocalFeedUi provides ui) { AgentTheme(dark = false) { MediaGrid(listOf(clip)) } } }

        fun middle(): Color = onRoot().captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2] }
        fun isFrame(c: Color) = colours.any { rgb ->
            abs(c.red * 255 - (rgb shr 16 and 0xFF)) < 8 && abs(c.green * 255 - (rgb shr 8 and 0xFF)) < 8 && abs(c.blue * 255 - (rgb and 0xFF)) < 8
        }
        mainClock.autoAdvance = false
        waitUntil(timeoutMillis = 10_000) { mainClock.advanceTimeByFrame(); isFrame(middle()) }
        val first = middle()
        // A few frames' time on, the card shows another one.
        waitUntil(timeoutMillis = 10_000) { mainClock.advanceTimeBy(40); isFrame(middle()) && middle() != first }
        assertNotEquals(first, middle())
    }

    /** A GIF of [frames] solid frames in turn, [width] x [height], 30 ms each, looping for ever. */
    private fun gameClip(width: Int, height: Int, frames: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val writer = ImageIO.getImageWritersByFormatName("gif").next()
        ImageIO.createImageOutputStream(out).use { stream ->
            writer.output = stream
            writer.prepareWriteSequence(null)
            repeat(frames) { i ->
                val frame = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
                frame.createGraphics().apply { color = java.awt.Color(colours[i % colours.size]); fillRect(0, 0, width, height); dispose() }
                val param = writer.defaultWriteParam
                val metadata = writer.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(frame), param)
                val format = metadata.nativeMetadataFormatName
                val root = metadata.getAsTree(format) as IIOMetadataNode
                fun child(name: String) = (0 until root.length).map { root.item(it) as IIOMetadataNode }.firstOrNull { it.nodeName == name }
                    ?: IIOMetadataNode(name).also(root::appendChild)
                child("GraphicControlExtension").apply {
                    setAttribute("disposalMethod", "none")
                    setAttribute("userInputFlag", "FALSE")
                    setAttribute("transparentColorFlag", "FALSE")
                    setAttribute("delayTime", "3")
                    setAttribute("transparentColorIndex", "0")
                }
                if (i == 0) {
                    child("ApplicationExtensions").appendChild(
                        IIOMetadataNode("ApplicationExtension").apply {
                            setAttribute("applicationID", "NETSCAPE")
                            setAttribute("authenticationCode", "2.0")
                            userObject = byteArrayOf(1, 0, 0)
                        },
                    )
                }
                metadata.setFromTree(format, root)
                writer.writeToSequence(IIOImage(frame, null, metadata), param)
            }
            writer.endWriteSequence()
        }
        writer.dispose()
        return out.toByteArray()
    }
}
