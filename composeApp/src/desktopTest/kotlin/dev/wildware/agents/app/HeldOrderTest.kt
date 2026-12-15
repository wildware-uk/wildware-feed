package dev.wildware.agents.app

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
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
import dev.wildware.agents.app.feed.jumpedUp
import dev.wildware.agents.app.feed.keptAnchor
import dev.wildware.agents.app.feed.movedBetween
import dev.wildware.agents.app.feed.movedCards
import dev.wildware.agents.app.feed.movedIds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The feed holds its order only while the owner is typing a reply, not while the cursor merely sits
 * in an empty box: else a reply that should take a card to the top stayed hidden until the owner
 * left the channel and came back. While it does hold, the pill counts cards that moved up too.
 */
@OptIn(ExperimentalTestApi::class)
class HeldOrderTest {
    private val agent = Agent("a1", "forge", "Builder", Presence.Online, hue = 0)
    private val project = FakeFeed.state.current
    private val replyBox = hasSetTextAction() and hasContentDescription("Reply")

    private fun reply(card: String, n: Int) = Reply("$card-r$n", Author.AgentAuthor(agent), "10:0$n", "Comment number $n on $card.")

    private fun card(n: Int) = FeedItem.Update("c$n", "9:4$n", agent, project, Level.Info, "Card number $n", "What card $n says.", replies = listOf(reply("c$n", 0)))

    private val cards = (1..4).map { card(it) }

    private fun feed(order: List<FeedItem.Update>, open: FeedItem.Update = cards[1]): FeedState =
        FakeFeed.state.copy(openThread = open, sections = listOf(FeedSection("Today", order)))

    /** What the engine sends when an agent replies on [item]: the reply, and the card first in the feed. */
    private fun replied(order: List<FeedItem.Update>, item: FeedItem.Update): List<FeedItem.Update> {
        val next = item.copy(replies = item.replies + reply(item.id, item.replies.size))
        return listOf(next) + order.filter { it.id != item.id }
    }

    private fun ComposeUiTest.start(): MutableState<FeedState> {
        val state = mutableStateOf(feed(cards))
        setContent { AgentTheme(dark = false) { FeedScreen(state.value) } }
        waitForIdle()
        onNode(replyBox).performClick()
        waitForIdle()
        onNode(replyBox).assertIsFocused()
        return state
    }

    private fun ComposeUiTest.top(title: String): Float {
        val nodes = onAllNodes(hasText(title)).fetchSemanticsNodes()
        if (nodes.size != 1) {
            val shown = onAllNodes(hasText("Card number", substring = true)).fetchSemanticsNodes()
                .map { it.config.getOrNull(SemanticsProperties.Text)?.joinToString() + " at " + it.boundsInRoot.top }
            throw AssertionError("$title shows ${nodes.size} times; the cards on screen: $shown")
        }
        return nodes[0].boundsInRoot.top
    }

    /** Whether card [n] shows above card 1, as a reply on it should put it. */
    private fun ComposeUiTest.onTop(n: Int): Boolean = top("Card number $n") < top("Card number 1")

    @Test
    fun anEmptyBoxWithTheCursorInItLetsACardMoveUp() = runDesktopComposeUiTest(1440, 2400) {
        val state = start()
        state.value = feed(replied(cards, cards[3]))
        waitForIdle()
        assertTrue(onTop(4), "the card a reply moved shows at the top at once")
    }

    @Test
    fun typingThenClearingHoldsForAMomentThenLetsGo() = runDesktopComposeUiTest(1440, 2400) {
        val state = start()
        onNode(replyBox).performTextInput("half a thought")
        onNode(replyBox).performTextClearance()
        mainClock.autoAdvance = false
        state.value = feed(replied(cards, cards[3]))
        mainClock.advanceTimeBy(500)
        assertTrue(!onTop(4), "held just after a key")
        mainClock.advanceTimeBy(4_000)
        assertTrue(onTop(4), "let go a few seconds after the last key")
    }

    @Test
    fun aCardMovedUpWhileTypingIsCountedInThePill() = runDesktopComposeUiTest(1440, 2400) {
        val state = start()
        onNode(replyBox).performTextInput("half a thought")
        waitForIdle()
        state.value = feed(replied(cards, cards[3]))
        waitForIdle()
        assertTrue(!onTop(4), "held while the owner types")
        val pill = hasText("1 new update") and hasClickAction()
        onNode(pill).assertIsDisplayed()
        onNode(pill).performClick()
        waitForIdle()
        assertTrue(onTop(4), "a tap on the pill lets it in")
    }

    @Test
    fun sendingLetsGoOfTheFeed() = runDesktopComposeUiTest(1440, 2400) {
        val state = start()
        onNode(replyBox).performTextInput("all done here")
        waitForIdle()
        val box = onNode(replyBox).fetchSemanticsNode().boundsInRoot
        val sends = onAllNodes(hasContentDescription("Send"))
        sends[sends.fetchSemanticsNodes().indexOfFirst { it.boundsInRoot.top == box.top }].performClick()
        mainClock.autoAdvance = false
        mainClock.advanceTimeBy(100)
        // The owner's own reply takes the card up, and then another agent's takes a second card up.
        val mine = replied(cards, cards[1])
        state.value = feed(mine, open = mine[0])
        // The feed follows it up and is done following, well within the few seconds typing holds for.
        mainClock.advanceTimeBy(1_500)
        mainClock.advanceTimeBy(300)
        state.value = feed(replied(mine, cards[3]), open = mine[0])
        mainClock.advanceTimeBy(500)
        assertTrue(onTop(2), "the sent reply's card went up")
        assertTrue(onTop(4), "the empty box doesn't hold the next one back")
    }

    @Test
    fun wordsTypedMoreThanTheTypingWindowAgoStillHoldTheOrder() = runDesktopComposeUiTest(1440, 2400) {
        val state = start()
        onNode(replyBox).performTextInput("half a thought")
        mainClock.autoAdvance = false
        mainClock.advanceTimeBy(4_500)
        state.value = feed(replied(cards, cards[3]))
        mainClock.advanceTimeBy(500)
        assertTrue(!onTop(4), "words still in the focused box hold the feed past the typing window")
        onNode(hasText("1 new update") and hasClickAction()).assertIsDisplayed()
    }

    @Test
    fun aCardMovingDownCountsOnce() {
        val ids = listOf("a", "b", "c", "d", "e")
        fun sections(order: List<String>) = listOf(FeedSection("Today", order.map { card(it.single() - 'a' + 1).copy(id = it) }))
        val held = sections(ids)
        // "a" drops below three others.
        assertEquals(1, movedCards(held, sections(listOf("b", "c", "d", "a", "e"))))
        // "d" rises past two.
        assertEquals(1, movedCards(held, sections(listOf("a", "d", "b", "c", "e"))))
        assertEquals(0, movedCards(held, held))
    }

    @Test
    fun theCardAReplySentToTheTopIsTheOneThatMoved() {
        val before = listOf("a", "b", "c", "d", "x", "y", "z")
        assertEquals(setOf("x"), movedIds(before, listOf("x", "a", "b", "c", "d", "y", "z")))
        // A new card on top, or one gone, moves nothing.
        assertEquals(emptySet(), movedIds(before, listOf("n") + before))
        assertEquals(emptySet(), movedIds(before, before - "c"))
    }

    @Test
    fun theCardsThatWentUpAreTheOnesThatMovedHoweverManyThereAre() {
        val before = listOf("a", "b", "c", "d", "e")
        assertEquals(setOf("e"), jumpedUp(before, listOf("e", "a", "b", "c", "d")))
        // Three cards went up past two: the three moved, though most of the feed did.
        assertEquals(setOf("c", "d", "e"), jumpedUp(before, listOf("c", "d", "e", "a", "b")))
        assertEquals(emptySet(), jumpedUp(before, listOf("n") + before - "c"))
    }

    @Test
    fun aCardThatChangedSectionMovedItselfAndTheCardsItFellPastDidNot() {
        fun card(id: String): FeedItem = FakeFeed.state.sections.flatMap { it.items }.filterIsInstance<FeedItem.Update>().first().copy(id = id)
        fun sections(vararg s: Pair<String, List<String>>) = s.map { (label, ids) -> FeedSection(label, ids.map(::card)) }
        // Question b answered: it leaves "Waiting on you" and falls below c, d and e.
        val before = sections("Waiting on you" to listOf("a", "b"), "Today" to listOf("c", "d", "e", "f"))
        val after = sections("Waiting on you" to listOf("a"), "Today" to listOf("c", "d", "e", "b", "f"))
        val ids = after.flatMap { s -> s.items.map { it.id } }
        assertEquals(setOf("b"), movedBetween(before, after, ids))
        // Read as one list, the cards it fell past look as if they went up.
        assertEquals(setOf("c", "d", "e"), jumpedUp(before.flatMap { s -> s.items.map { it.id } }, ids))
        // Unpinned too, alongside a reply taking f up.
        val pinned = sections("Pinned" to listOf("a"), "Today" to listOf("b", "c", "f"))
        val unpinned = sections("Today" to listOf("f", "b", "a", "c"))
        assertEquals(setOf("a", "f"), movedBetween(pinned, unpinned, listOf("f", "b", "a", "c")))
    }

    @Test
    fun theViewHoldsOnToTheFirstCardOnScreenThatStayed() {
        val cards = setOf("a", "x", "y", "z")
        // The heading and card x went by; y is the first that stayed.
        assertEquals("y", keptAnchor(listOf("section-1", "x", "y", "z"), moved = setOf("x"), cards))
        assertEquals(null, keptAnchor(listOf("header", "x"), moved = setOf("x"), cards))
    }
}
