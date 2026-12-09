package dev.wildware.agents.app

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.feed.Attachment
import dev.wildware.agents.app.feed.FakeFeed
import dev.wildware.agents.app.feed.FeedUi
import dev.wildware.agents.app.feed.LocalFeedUi
import dev.wildware.agents.app.feed.MediaGrid
import dev.wildware.agents.app.feed.ScreenPreview
import dev.wildware.agents.app.feed.VideoSource
import kotlin.test.Test
import kotlin.test.assertEquals

/** A card with more than four videos: the "+N" tile shows the rest, so every video can be played. */
@OptIn(ExperimentalTestApi::class)
class ManyVideosTest {
    private val videos = (1..6).map { Attachment("Clip $it", "Clip $it", 16f / 9f, url = null, video = VideoSource("https://dash.test/media/v$it/video", "0:0$it")) }
    private val ui = FeedUi(ScreenPreview(), mutableStateOf(FakeFeed.state)) {}

    @Test
    fun plusNShowsEveryVideo() = runComposeUiTest {
        setContent {
            CompositionLocalProvider(LocalFeedUi provides ui) { AgentTheme(dark = false) { MediaGrid(videos) } }
        }
        assertEquals(0, onAllNodesWithContentDescription("Play video 5 of 6, 0:05").fetchSemanticsNodes().size, "only four show at first")
        onAllNodesWithContentDescription("Play video 4 of 6, 0:04, and 2 more").onFirst().performClick()
        waitForIdle()
        for (i in 1..6) {
            assertEquals(1, onAllNodesWithContentDescription("Play video $i of 6, 0:0$i").fetchSemanticsNodes().size, "video $i is there")
        }
        onAllNodesWithContentDescription("Play video 6 of 6, 0:06").onFirst().performClick()
        waitForIdle()
        assertEquals("https://dash.test/media/v6/video", ui.inlineVideo?.url ?: ui.playing?.url, "the sixth plays")
    }
}
