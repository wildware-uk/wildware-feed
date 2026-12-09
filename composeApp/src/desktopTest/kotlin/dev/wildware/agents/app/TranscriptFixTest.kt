package dev.wildware.agents.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.feed.FakeFeed
import dev.wildware.agents.app.feed.FeedEvent
import dev.wildware.agents.app.feed.FeedItem
import dev.wildware.agents.app.feed.FeedScreen
import dev.wildware.agents.app.feed.TranscriptFix
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A voice note an agent corrected: the fixed words, who fixed it, and Decline and Edit for the owner. */
@OptIn(ExperimentalTestApi::class)
class TranscriptFixTest {
    private val events = mutableListOf<FeedEvent>()
    private val base = FakeFeed.state.sections.flatMap { it.items }.filterIsInstance<FeedItem.Post>().first()
    private val fix = TranscriptFix("m1", original = "send the wafer to Kathy", agentName = "forge", byOwner = false)

    private fun ComposeUiTest.show(fix: TranscriptFix) {
        val post = base.copy(body = "send the waiver to Cathy", voice = true, transcriptFix = fix, replies = emptyList())
        val state = FakeFeed.state.copy(sections = listOf(FakeFeed.state.sections.first().copy(items = listOf(post))))
        setContent { AgentTheme(dark = false) { Box(Modifier.size(390.dp, 2000.dp)) { FeedScreen(state) { events += it } } } }
    }

    @Test
    fun aFixedNoteShowsWhoFixedItAndBothButtons() = runDesktopComposeUiTest(390, 2000) {
        show(fix)
        onNodeWithText("Fixed by forge", substring = true).performScrollTo().assertExists()
        onNodeWithText("Decline").assertExists()
        onNodeWithText("Edit").assertExists()
        onNodeWithText("Heard:", substring = true).assertDoesNotExist()
        onNodeWithText("Fixed by forge", substring = true).performClick()
        onNodeWithText("Heard: send the wafer to Kathy").assertExists()
    }

    @Test
    fun declineIsSentForThatMessage() = runDesktopComposeUiTest(390, 2000) {
        show(fix)
        onNodeWithText("Decline").performScrollTo().performClick()
        waitForIdle()
        assertEquals("m1", events.filterIsInstance<FeedEvent.DeclineFix>().single().messageId)
    }

    @Test
    fun editOpensAnEditorAndSaveSendsTheWords() = runDesktopComposeUiTest(390, 2000) {
        show(fix)
        onNodeWithText("Edit").performScrollTo().performClick()
        onNodeWithText("Edit what you said").assertExists()
        onNodeWithText("Save").performClick()
        waitForIdle()
        val sent = events.filterIsInstance<FeedEvent.EditFix>().single()
        assertEquals("m1", sent.messageId)
        assertEquals("send the waiver to Cathy", sent.text)
    }

    @Test
    fun onceTheOwnerEditedTheButtonsGoAndItSaysSo() = runDesktopComposeUiTest(390, 2000) {
        show(fix.copy(byOwner = true))
        onNodeWithText("Edited by you", substring = true).performScrollTo().assertExists()
        onNodeWithText("Decline").assertDoesNotExist()
        assertTrue(events.isEmpty())
    }

    @Test
    fun othersSeeWhoEditedAndOnlyTheButtonsTheyMayUse() = runDesktopComposeUiTest(390, 2000) {
        show(fix.copy(byOwner = true, editor = "Sam"))
        onNodeWithText("Edited by Sam", substring = true).performScrollTo().assertExists()
    }

    @Test
    fun anAdminMayDeclineButNotEdit() = runDesktopComposeUiTest(390, 2000) {
        show(fix.copy(canEdit = false))
        onNodeWithText("Decline").performScrollTo().assertExists()
        onNodeWithText("Edit").assertDoesNotExist()
    }

    @Test
    fun aMemberWhoDidNotSpeakSeesNoButtons() = runDesktopComposeUiTest(390, 2000) {
        show(fix.copy(canDecline = false, canEdit = false))
        onNodeWithText("Fixed by forge", substring = true).performScrollTo().assertExists()
        onNodeWithText("Decline").assertDoesNotExist()
        onNodeWithText("Edit").assertDoesNotExist()
    }
}
