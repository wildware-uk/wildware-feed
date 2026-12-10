package dev.wildware.agents.app

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.feed.Attachment
import dev.wildware.agents.app.feed.FakeFeed
import dev.wildware.agents.app.feed.FeedUi
import dev.wildware.agents.app.feed.LocalFeedUi
import dev.wildware.agents.app.feed.MediaGrid
import dev.wildware.agents.app.feed.ScreenPreview
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A GIF on its own plays, from its original; GIFs side by side in a grid stay still, from their
 * still copy. What each tile asks the image loader for says which.
 */
@OptIn(ExperimentalTestApi::class, DelicateCoilApi::class)
class GifTilesTest {
    /** Each request as (address, asked to stay still). */
    private val asked = Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
    private val ui = FeedUi(ScreenPreview(), mutableStateOf(FakeFeed.state)) {}

    private fun gif(id: String) = Attachment(
        "$id.gif", "$id.gif", 1f,
        url = "https://dash.test/media/$id/original",
        stillUrl = "https://dash.test/media/$id/thumb-1600",
    )

    @BeforeTest
    fun recordRequests() {
        val loader = ImageLoader.Builder(PlatformContext.INSTANCE)
            .components {
                add(
                    Interceptor { chain ->
                        asked += chain.request.data.toString() to ("still" in chain.request.memoryCacheKeyExtras)
                        ErrorResult(null, chain.request, IllegalStateException("not loaded in tests")) as ImageResult
                    },
                )
            }
            .build()
        SingletonImageLoader.setUnsafe(loader)
    }

    @AfterTest
    fun forgetLoader() = SingletonImageLoader.reset()

    @Test
    fun aGifOnItsOwnPlaysFromItsOriginal() = runComposeUiTest {
        setContent { CompositionLocalProvider(LocalFeedUi provides ui) { AgentTheme(dark = false) { MediaGrid(listOf(gif("one"))) } } }
        waitUntil { asked.isNotEmpty() }
        assertEquals(listOf("https://dash.test/media/one/original" to false), asked.distinct())
    }

    @Test
    fun gifsSideBySideStayStillFromTheirCopies() = runComposeUiTest {
        setContent { CompositionLocalProvider(LocalFeedUi provides ui) { AgentTheme(dark = false) { MediaGrid(listOf(gif("a"), gif("b"))) } } }
        waitUntil { asked.distinct().size >= 2 }
        assertEquals(
            setOf("https://dash.test/media/a/thumb-1600" to true, "https://dash.test/media/b/thumb-1600" to true),
            asked.toSet(),
        )
    }
}
