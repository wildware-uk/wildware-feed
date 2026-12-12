package dev.wildware.agents.app

import androidx.compose.runtime.mutableStateOf
import dev.wildware.agents.app.feed.FakeFeed
import dev.wildware.agents.app.feed.FeedItem
import dev.wildware.agents.app.feed.FeedUi
import dev.wildware.agents.app.feed.OpenCard
import dev.wildware.agents.app.feed.ScreenPreview
import dev.wildware.agents.app.feed.goTo
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlinx.coroutines.runBlocking

/** A link to a card shows it in the feed, even when the Docs, Board or Media tab was open. */
class GoToClosesTabsTest {
    private val update = FakeFeed.state.sections.flatMap { it.items }.filterIsInstance<FeedItem.Update>().first()
    private fun ui() = FeedUi(ScreenPreview(), mutableStateOf(FakeFeed.state)) {}

    @Test
    fun openingACardLeavesTheTabs() {
        val ui = ui()
        ui.docsOpen = true
        ui.boardOpen = true
        ui.mediaOpen = true
        runBlocking { ui.goTo(OpenCard(null, update.id)) }
        assertFalse(ui.docsOpen)
        assertFalse(ui.boardOpen)
        assertFalse(ui.mediaOpen)
    }
}
