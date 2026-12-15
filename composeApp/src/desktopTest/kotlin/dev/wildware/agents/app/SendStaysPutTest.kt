package dev.wildware.agents.app

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.feed.Agent
import dev.wildware.agents.app.feed.Author
import dev.wildware.agents.app.feed.FakeFeed
import dev.wildware.agents.app.feed.FeedItem
import dev.wildware.agents.app.feed.FeedScreen
import dev.wildware.agents.app.feed.FeedSection
import dev.wildware.agents.app.feed.FeedState
import dev.wildware.agents.app.feed.Level
import dev.wildware.agents.app.feed.Presence
import dev.wildware.agents.app.feed.Reply
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Sending a reply from a card's box in the feed (Ctrl+Enter) leaves the card where it is on screen,
 * even when the card is already the newest and other cards were held back while the owner typed.
 */
@OptIn(ExperimentalTestApi::class)
class SendStaysPutTest {
    private val agent = Agent("a1", "forge", "Builder", Presence.Online, hue = 0)
    private val project = FakeFeed.state.current
    private val replyBox = hasSetTextAction() and hasContentDescription("Reply")

    private fun reply(card: String, n: Int, owner: Boolean = false) = Reply(
        "$card-r$n",
        if (owner) Author.Owner("You", null) else Author.AgentAuthor(agent),
        "10:0$n",
        "Comment number $n on $card.",
    )

    private fun card(n: Int, replies: Int = 1) = FeedItem.Update(
        "c$n", "9:4$n", agent, project, Level.Info, "Card number $n", "What card $n says.",
        replies = List(replies) { reply("c$n", it) },
    )

    private fun feed(order: List<FeedItem.Update>, open: FeedItem.Update): FeedState =
        FakeFeed.state.copy(openThread = open, sections = listOf(FeedSection("Today", order)))

    /** [item] with one more reply, first in the feed. */
    private fun replied(order: List<FeedItem.Update>, item: FeedItem.Update, owner: Boolean = false): List<FeedItem.Update> {
        val next = item.copy(replies = item.replies + reply(item.id, item.replies.size, owner))
        return listOf(next) + order.filter { it.id != item.id }
    }

    private fun ComposeUiTest.show(state: MutableState<FeedState>) {
        setContent { AgentTheme(dark = false) { FeedScreen(state.value) } }
        waitForIdle()
    }

    private fun ComposeUiTest.top(title: String) = onNodeWithText(title).fetchSemanticsNode().boundsInRoot.top

    private fun ComposeUiTest.typeAndSend() {
        onNode(replyBox).performClick()
        onNode(replyBox).performTextInput("on it")
        waitForIdle()
        onNode(replyBox).performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Enter) } }
        waitForIdle()
    }

    @Test
    fun sendingOnTheTopCardLeavesItWhereItIs() = runDesktopComposeUiTest(1440, 900) {
        val cards = (1..8).map { card(it) }
        val state = mutableStateOf(feed(cards, open = cards[0]))
        show(state)
        val one = top("Card number 1")
        typeAndSend()
        assertEquals(one, top("Card number 1"), "on send")
        state.value = feed(replied(cards, cards[0], owner = true), open = cards[0])
        waitForIdle()
        assertEquals(one, top("Card number 1"), "once the reply lands")
    }

    @Test
    fun sendingOnTheTopCardAfterOthersWereHeldBackLeavesItWhereItIs() = runDesktopComposeUiTest(1440, 900) {
        var cards = (1..8).map { card(it) }
        val state = mutableStateOf(feed(cards, open = cards[0]))
        show(state)
        val one = top("Card number 1")
        onNode(replyBox).performClick()
        onNode(replyBox).performTextInput("on it")
        waitForIdle()
        // Agents reply on cards 3, 5 and 7 while the owner types: held back, so nothing moves.
        for (n in listOf(3, 5, 7)) cards = replied(cards, cards.first { it.id == "c$n" })
        state.value = feed(cards, open = cards.first { it.id == "c1" })
        waitForIdle()
        assertEquals(one, top("Card number 1"), "while typing")
        onNode(replyBox).performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Enter) } }
        waitForIdle()
        assertEquals(one, top("Card number 1"), "on send")
        val c1 = cards.first { it.id == "c1" }
        state.value = feed(replied(cards, c1, owner = true), open = c1)
        waitForIdle()
        assertEquals(one, top("Card number 1"), "once the reply lands")
    }

    @Test
    fun sendingOnALongTopCardScrolledToItsBoxLeavesTheBoxWhereItIs() = runDesktopComposeUiTest(1440, 900) {
        var cards = listOf(card(1, replies = 12)) + (2..8).map { card(it) }
        val state = mutableStateOf(feed(cards, open = cards[0]))
        show(state)
        onNode(replyBox).performClick()
        waitForIdle()
        val box = onNode(replyBox).fetchSemanticsNode().boundsInRoot.top
        onNode(replyBox).performTextInput("on it")
        waitForIdle()
        for (n in listOf(3, 5)) cards = replied(cards, cards.first { it.id == "c$n" })
        state.value = feed(cards, open = cards.first { it.id == "c1" })
        waitForIdle()
        onNode(replyBox).performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Enter) } }
        waitForIdle()
        assertEquals(box, onNode(replyBox).fetchSemanticsNode().boundsInRoot.top, "on send")
        val c1 = cards.first { it.id == "c1" }
        state.value = feed(replied(cards, c1, owner = true), open = c1)
        waitForIdle()
        val after = onNode(replyBox).fetchSemanticsNode().boundsInRoot.top
        // The new reply goes in above the box; nothing else moves it.
        assert(after - box in 0f..120f) { "box moved from $box to $after once the reply landed" }
    }
}
