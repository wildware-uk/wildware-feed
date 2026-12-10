package dev.wildware.agents.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import dev.wildware.agents.MediaView
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.engine.FeedMapper
import dev.wildware.agents.app.feed.Choice
import dev.wildware.agents.app.feed.FakeFeed
import dev.wildware.agents.app.feed.FeedItem
import dev.wildware.agents.app.feed.FeedScreen
import dev.wildware.agents.app.feed.FeedUi
import dev.wildware.agents.app.feed.LocalFeedUi
import dev.wildware.agents.app.feed.LogoChoice
import dev.wildware.agents.app.feed.MediaGrid
import dev.wildware.agents.app.feed.QuestionCard
import dev.wildware.agents.app.feed.ScreenPreview
import kotlinx.datetime.TimeZone
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A GIF from the dashboard, through the mapper and onto the screen: on its own on a card it plays
 * from its original; in a grid of several, as a choice to pick or as a logo to pick, it is a small
 * tile and stays still, from its still copy. What each picture asks the image loader for says which.
 */
@OptIn(ExperimentalTestApi::class, DelicateCoilApi::class)
class GifTilesTest {
    /** Each request as (address, asked to stay still). */
    private val asked = Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
    private val ui = FeedUi(ScreenPreview(), mutableStateOf(FakeFeed.state)) {}
    private val mapper = FeedMapper("https://dash.test/", now = { 0L }, zone = TimeZone.UTC)

    /** A GIF as the dashboard describes it, through the mapper. */
    private fun gif(id: String) = mapper.docMedia(
        MediaView(
            id = id, kind = "image", status = "ready", variants = listOf("original", "thumb-640", "thumb-1600"),
            filename = "$id.gif", bytes = 784_614, mime = "image/gif", width = 640, height = 360,
        ),
    ).tile!!

    private fun original(id: String) = "https://dash.test/media/$id/original" to false
    private fun still(id: String) = "https://dash.test/media/$id/thumb-1600" to true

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

    /** What was asked for the pictures with these ids. */
    private fun askedFor(vararg ids: String) = asked.filter { (url, _) -> ids.any { "/media/$it/" in url } }.toSet()

    @Test
    fun aGifOnItsOwnPlaysFromItsOriginal() = runComposeUiTest {
        setContent { CompositionLocalProvider(LocalFeedUi provides ui) { AgentTheme(dark = false) { MediaGrid(listOf(gif("one"))) } } }
        waitUntil { asked.isNotEmpty() }
        assertEquals(setOf(original("one")), askedFor("one"))
    }

    @Test
    fun gifsSideBySideStayStillFromTheirCopies() = runComposeUiTest {
        setContent { CompositionLocalProvider(LocalFeedUi provides ui) { AgentTheme(dark = false) { MediaGrid(listOf(gif("a"), gif("b"))) } } }
        waitUntil { askedFor("a", "b").size >= 2 }
        assertEquals(setOf(still("a"), still("b")), askedFor("a", "b"))
    }

    @Test
    fun gifsToChooseByStayStill() = runComposeUiTest {
        val question = FakeFeed.state.sections.flatMap { it.items }.filterIsInstance<FeedItem.Question>().first { it.hasPictures }
            .copy(choices = listOf(Choice("A", image = gif("a")), Choice("B", image = gif("b"))))
        setContent { CompositionLocalProvider(LocalFeedUi provides ui) { AgentTheme(dark = false) { QuestionCard(question) } } }
        waitUntil { askedFor("a", "b").size >= 2 }
        assertEquals(setOf(still("a"), still("b")), askedFor("a", "b"))
    }

    @Test
    fun gifsToPickAsTheLogoStayStill() = runComposeUiTest {
        val state = FakeFeed.state.copy(logoChoices = listOf(LogoChoice("a", gif("a")), LogoChoice("b", gif("b"))))
        setContent { AgentTheme(dark = true) { Box(Modifier.size(1440.dp, 900.dp)) { FeedScreen(state, onEvent = {}) } } }
        onNode(hasContentDescription("Channel settings")).performClick()
        onNode(hasContentDescription("Use picture 2 as the logo")).performScrollTo()
        waitUntil { askedFor("a", "b").size >= 2 }
        assertEquals(setOf(still("a"), still("b")), askedFor("a", "b"))
    }
}
