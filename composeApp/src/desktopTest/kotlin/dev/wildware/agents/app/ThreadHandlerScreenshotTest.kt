package dev.wildware.agents.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.feed.Assignee
import dev.wildware.agents.app.feed.AssignState
import dev.wildware.agents.app.feed.FakeFeed
import dev.wildware.agents.app.feed.FeedItem
import dev.wildware.agents.app.feed.FeedScreen
import dev.wildware.agents.app.feed.FeedState
import dev.wildware.agents.app.feed.SafeArea
import dev.wildware.agents.app.feed.ScreenPreview
import dev.wildware.agents.app.feed.ThreadHandler
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test

/** Who handles each thread (docs/THREAD_RESPONDER.md): the card chip, the thread's header and the hand-over list. */
@OptIn(ExperimentalTestApi::class)
class ThreadHandlerScreenshotTest {
    private val outDir = File(System.getProperty("screenshots.dir") ?: "build/screenshots").apply { mkdirs() }

    /** Each card handled by its own agent, the others in its thread "also here". */
    private val state: FeedState = FakeFeed.state.let { s ->
        fun FeedItem.handled(): FeedItem = when (this) {
            // Every other update handed to another agent, so its card shows the chip; the rest keep their own.
            is FeedItem.Update -> {
                val other = s.agents.first { it.id != agent.id }
                val by = if (id.hashCode() % 2 == 0) agent else other
                copy(handler = ThreadHandler(by, others = s.agents.filter { it.id != by.id }.take(2)))
            }
            is FeedItem.Post -> copy(handler = ThreadHandler(if (author is dev.wildware.agents.app.feed.Author.AgentAuthor) s.agents.first() else null, others = s.agents.drop(1).take(1)))
            is FeedItem.Question -> copy(handler = ThreadHandler(agent, canHandOver = false))
        }
        s.copy(
            sections = s.sections.map { section -> section.copy(items = section.items.map { it.handled() }) },
            openThread = (s.openThread?.handled() as? dev.wildware.agents.app.feed.Threaded),
        )
    }

    private fun ComposeUiTest.show(scale: Float, dark: Boolean, safeArea: SafeArea, shown: FeedState = state, preview: ScreenPreview = ScreenPreview()) = setContent {
        CompositionLocalProvider(LocalDensity provides Density(scale)) {
            AgentTheme(dark = dark) { Box(Modifier.fillMaxSize()) { FeedScreen(shown, safeArea, preview = preview, onEvent = {}) } }
        }
    }

    private fun ComposeUiTest.save(name: String) {
        waitForIdle()
        val file = File(outDir, "$name.png")
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", file)
        println("screenshot: ${file.absolutePath}")
    }

    /** The hand-over list open on the open thread's card. */
    private val handingOver: FeedState = state.copy(
        assign = AssignState(
            kind = "update", id = state.openThread!!.id, title = state.openThread!!.title, loaded = true, handOver = true,
            current = "agent:" + state.agents.first().id,
            candidates = state.agents.map { Assignee("agent:" + it.id, it.name, isAgent = true, canRead = it.name != "quill", hue = it.hue) },
        ),
    )

    private val phoneArea = SafeArea(top = 54.dp, bottom = 34.dp)

    @Test fun desktopDark() = runDesktopComposeUiTest(2880, 1800) { show(2f, true, SafeArea()); save("desktop-dark-thread-handler") }
    @Test fun desktopLight() = runDesktopComposeUiTest(2880, 1800) { show(2f, false, SafeArea()); save("desktop-light-thread-handler") }
    @Test fun desktopHandOverDark() = runDesktopComposeUiTest(2880, 1800) { show(2f, true, SafeArea(), handingOver); save("desktop-dark-hand-over") }
    @Test fun phoneFeedDark() = runDesktopComposeUiTest(1170, 2532) { show(3f, true, phoneArea); save("phone-dark-thread-handler") }
    @Test fun phoneThreadDark() = runDesktopComposeUiTest(1170, 2532) { show(3f, true, phoneArea, preview = ScreenPreview(threadOpen = true)); save("phone-dark-thread-handler-open") }
}
