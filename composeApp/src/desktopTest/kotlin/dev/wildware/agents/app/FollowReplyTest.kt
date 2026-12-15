package dev.wildware.agents.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.feed.FakeFeed
import dev.wildware.agents.app.feed.FeedEvent
import dev.wildware.agents.app.feed.FeedItem
import dev.wildware.agents.app.feed.FeedScreen
import dev.wildware.agents.app.feed.FeedSection
import dev.wildware.agents.app.feed.FeedState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Replying on a card further down makes it the newest, so it jumps to the top of the feed. The
 * feed goes with it, so the card and its open reply box don't vanish from under the owner.
 */
@OptIn(ExperimentalTestApi::class)
class FollowReplyTest {
    private val events = mutableListOf<FeedEvent>()
    private val base = FakeFeed.state.sections.flatMap { it.items }.filterIsInstance<FeedItem.Update>().first()
    private val cards = (1..8).map { n ->
        base.copy(id = "c$n", title = "Card number $n", body = "What card $n says.", replies = emptyList(), unreadReplies = 0, attachments = emptyList())
    }
    private fun feed(order: List<FeedItem.Update>, open: FeedItem.Update? = null): FeedState =
        FakeFeed.state.copy(openThread = open, sections = listOf(FakeFeed.state.sections.first().copy(items = order)))

    /** Card [n] moved to the top, as its newest reply puts it once the server has it. */
    private fun bumped(n: Int) = feed(listOf(cards[n - 1]) + cards.filter { it.id != "c$n" })

    private var state by mutableStateOf(feed(cards, open = cards[4]))
    private val replyBox = hasSetTextAction() and hasContentDescription("Reply")

    private fun ComposeUiTest.show(startAt: String = "c4") {
        // Opened at card 4, so card 5 with its reply box sits under it, away from the top.
        setContent { AgentTheme(dark = false) { FeedScreen(state, startAt = startAt, onEvent = { events += it }) } }
        waitForIdle()
    }

    private fun ComposeUiTest.reply(text: String) {
        onNode(replyBox).performTextInput(text)
        val field = onNode(replyBox).fetchSemanticsNode().boundsInRoot
        val sends = onAllNodes(hasContentDescription("Send"))
        val inThread = sends.fetchSemanticsNodes().indexOfFirst { it.boundsInRoot.top == field.top }
        sends[inThread].performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
    }

    private fun ComposeUiTest.top(title: String) = onNodeWithText(title).fetchSemanticsNode().boundsInRoot.top

    @Test
    fun replyingOnTheFifthCardFollowsItToTheTop() = runDesktopComposeUiTest(width = 1440, height = 900) {
        show()
        onNodeWithText("Card number 5").assertIsDisplayed()
        onNodeWithText("Card number 1").assertDoesNotExist()
        reply("on it")
        assertEquals(FeedEvent.SendReply("c5", "on it", answers = null), events.filterIsInstance<FeedEvent.SendReply>().single())
        // Nothing moves until the reply lands and the card takes its new place.
        onNodeWithText("Card number 4").assertIsDisplayed()
        state = bumped(5)
        waitForIdle()
        onNodeWithText("Card number 5").assertIsDisplayed()
        onNodeWithText("Card number 1").assertIsDisplayed()
        assertTrue(top("Card number 5") < top("Card number 1"), "card 5 is first now, and the feed is at its top")
        // The reply box is still open on it, ready for more.
        onNode(replyBox).assertIsDisplayed()
    }

    @Test
    fun anAgentsPostWhileTheReplyIsOnItsWayDoesNotUseUpTheFollow() = runDesktopComposeUiTest(width = 1440, height = 900) {
        show()
        reply("on it")
        // An agent posts on card 7 first: it jumps to the top and card 5 slips one place down.
        state = feed(listOf(cards[6]) + cards.filter { it.id != "c7" })
        waitForIdle()
        onNodeWithText("Card number 1").assertDoesNotExist()
        // Then the owner's reply lands and card 5 goes first: the feed still follows it.
        state = feed(listOf(cards[4], cards[6]) + cards.filter { it.id != "c5" && it.id != "c7" })
        waitForIdle()
        onNodeWithText("Card number 5").assertIsDisplayed()
        onNodeWithText("Card number 7").assertIsDisplayed()
        assertTrue(top("Card number 5") < top("Card number 7"), "card 5 is first and the feed is at its top")
    }

    @Test
    fun someoneElsesReplyLeavesTheViewAlone() = runDesktopComposeUiTest(width = 1440, height = 900) {
        show()
        // An agent replies on card 6: it moves to the top, and the owner stays where they were.
        state = bumped(6)
        waitForIdle()
        onNodeWithText("Card number 4").assertIsDisplayed()
        onNodeWithText("Card number 1").assertDoesNotExist()
    }

    @Test
    fun theFeedGoesWithTheCardInTheFrameItMovesWithoutScrollingThroughTheFeed() = runDesktopComposeUiTest(width = 1440, height = 900) {
        show()
        reply("on it")
        mainClock.autoAdvance = false
        state = bumped(5)
        // No long scroll up through the feed: the card and the top are there at once.
        repeat(2) { mainClock.advanceTimeByFrame() }
        onNodeWithText("Card number 5").assertIsDisplayed()
        onNodeWithText("Card number 1").assertIsDisplayed()
        assertTrue(top("Card number 5") < top("Card number 1"), "card 5 is first, and the feed is at its top")
    }

    @Test
    fun scrollingAwayBeforeTheReplyLandsLeavesTheViewWhereTheOwnerWent() = runDesktopComposeUiTest(width = 1440, height = 900) {
        show()
        reply("on it")
        // The owner reads on down while the reply is on its way.
        onRoot().performMouseInput {
            moveTo(Offset(720f, 450f))
            scroll(3f)
        }
        waitForIdle()
        onNodeWithText("Card number 1").assertDoesNotExist()
        state = bumped(5)
        waitForIdle()
        // They chose where to be: the reply landing late doesn't take them back up.
        onNodeWithText("Card number 1").assertDoesNotExist()
    }

    @Test
    fun aCardAtTheTopOfTheScreenMovingUpLeavesTheViewWhereItWas() = runDesktopComposeUiTest(width = 1440, height = 900) {
        // Opened at card 4: it is the first card on screen.
        show(startAt = "c4")
        onNodeWithText("Card number 4").assertIsDisplayed()
        val five = top("Card number 5")
        // An agent replies on card 4: it goes to the top of the feed. The list used to hold on to
        // it and go to the top too; the owner stays with the cards they were reading.
        state = bumped(4)
        waitForIdle()
        onNodeWithText("Card number 1").assertDoesNotExist()
        assertEquals(five, top("Card number 5"), "card 5 stays exactly where it was")
    }

    @Test
    fun onAPhoneACardAtTheTopOfTheScreenMovingUpLeavesTheViewWhereItWas() = runDesktopComposeUiTest(width = 390, height = 844) {
        state = feed(cards)
        show(startAt = "c4")
        onNodeWithText("Card number 4").assertIsDisplayed()
        val five = top("Card number 5")
        // As the owner's own reply from the thread screen does once it lands.
        state = bumped(4)
        waitForIdle()
        onNodeWithText("Card number 1").assertDoesNotExist()
        assertEquals(five, top("Card number 5"), "card 5 stays exactly where it was")
    }

    @Test
    fun aCardThatMovedWhileTheBoardWasOpenLeavesTheFeedWhereItWas() = runDesktopComposeUiTest(width = 1440, height = 900) {
        state = feed(cards)
        show(startAt = "c4")
        val five = top("Card number 5")
        onRoot().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.B) } }
        waitForIdle()
        onNodeWithText("Card number 5").assertDoesNotExist()
        // The owner replies on card 4 from the board: it goes to the top of the feed meanwhile.
        state = bumped(4)
        waitForIdle()
        onRoot().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.B) } }
        waitForIdle()
        // Back on the feed, it is where they left it, not at the top with card 4.
        onNodeWithText("Card number 1").assertDoesNotExist()
        assertEquals(five, top("Card number 5"), "card 5 is exactly where it was")
    }

    @Test
    fun aCardMovingUpMidFlingLetsTheFlingRunOnAndMovesItOnceItStops() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val many = (1..30).map { n -> cards[0].copy(id = "c$n", title = "Card number $n", body = "What card $n says.") }
        fun shown(n: Int) = onAllNodesWithText("Card number $n").fetchSemanticsNodes().isNotEmpty()
        state = feed(many)
        show(startAt = "c2")
        mainClock.autoAdvance = false
        // The owner flings the feed up, as phones do most.
        onRoot().performTouchInput { swipeUp(startY = 800f, endY = 300f, durationMillis = 100) }
        mainClock.advanceTimeBy(48)
        // Mid-fling, an agent replies on the first card on screen: it goes to the top of the feed.
        val n = (1..30).first { shown(it) }
        state = feed(listOf(many[n - 1]) + many.filter { it.id != "c$n" })
        mainClock.advanceTimeByFrame()
        val next = top("Card number ${n + 1}")
        mainClock.advanceTimeBy(64)
        // Keeping the place used to stop the fling dead, the frame the change went in.
        assertTrue(top("Card number ${n + 1}") < next - 20, "the fling runs on")
        mainClock.autoAdvance = true
        waitForIdle()
        // Once it stops the move goes in: card n is the newest, above card 1.
        repeat(8) { onRoot().performMouseInput { moveTo(center); scroll(-2000f) }; waitForIdle() }
        assertTrue(top("Card number $n") < top("Card number 1"), "card $n went up as the fling stopped")
    }

    /**
     * Flings toward the end of a feed of 12 cards; mid-fling an older page of 12 more arrives, with
     * the first card on screen going to the top too when [alsoMoves]. Gives the lowest card on
     * screen once the fling has had time to carry on.
     */
    private fun ComposeUiTest.olderPageMidFling(alsoMoves: Boolean): Int {
        state = feed(many.take(12))
        show(startAt = "c8")
        mainClock.autoAdvance = false
        onRoot().performTouchInput { swipeUp(startY = 800f, endY = 300f, durationMillis = 100) }
        mainClock.advanceTimeBy(48)
        val n = (1..12).first { shown(it) }
        state = feed(if (alsoMoves) listOf(many[n - 1]) + many.filter { it.id != "c$n" } else many)
        mainClock.advanceTimeBy(400)
        val lowest = (1..24).last { shown(it) }
        mainClock.autoAdvance = true
        waitForIdle()
        return lowest
    }

    @Test
    fun anOlderPageArrivingMidFlingIsThereToFlingOnInto() = runDesktopComposeUiTest(width = 1440, height = 900) {
        // It used to wait for the fling to stop, so the fling hit the old end and stopped dead.
        assertTrue(olderPageMidFling(alsoMoves = false) > 13, "the fling went on past card 12")
    }

    @Test
    fun anOlderPageArrivingMidFlingAsACardMovesIsThereToFlingOnInto() = runDesktopComposeUiTest(width = 1440, height = 900) {
        // The move waits for the fling to stop; the older page doesn't.
        assertTrue(olderPageMidFling(alsoMoves = true) > 13, "the fling went on past card 12")
    }

    private val many = (1..24).map { n -> cards[0].copy(id = "c$n", title = "Card number $n", body = "What card $n says.") }
    private fun ComposeUiTest.shown(n: Int) = onAllNodesWithText("Card number $n").fetchSemanticsNodes().isNotEmpty()

    @Test
    fun withADraftInItsBoxAnOlderPageStillShowsAsTheOwnerScrollsDown() = runDesktopComposeUiTest(width = 1440, height = 900) {
        state = feed(many.take(12), open = many[7])
        show(startAt = "c8")
        // A draft: the box keeps the cursor as the owner wheels on down the feed, which holds its order.
        onNode(replyBox).performTextInput("A draft")
        waitForIdle()
        // An older page loads.
        state = feed(many, open = many[7])
        waitForIdle()
        repeat(10) { onRoot().performMouseInput { moveTo(center); scroll(2000f) }; waitForIdle() }
        // The older page used to wait for the box to let go, so the feed stopped at card 12.
        assertTrue((13..24).any { shown(it) }, "the older page shows")
    }

    @Test
    fun anOlderPageShownMidScrollStaysAsTheOwnerStartsTyping() = runDesktopComposeUiTest(width = 1440, height = 900) {
        // Card 7's thread is open, so its reply box shows once it loads.
        state = feed(many.take(6), open = many[6])
        show(startAt = "c3")
        // The owner is dragging the feed down as card 3, first on screen, goes up and an older page
        // arrives: the order holds for the drag, the older page shows.
        onRoot().performTouchInput { down(Offset(720f, 600f)); moveBy(Offset(0f, -30f)) }
        waitForIdle()
        state = feed(listOf(many[2]) + many.filter { it.id != "c3" }.take(7), open = many[6])
        waitForIdle()
        onRoot().performTouchInput { repeat(10) { moveBy(Offset(0f, -150f)) } }
        waitForIdle()
        assertTrue(shown(7), "card 7, from the older page, shows")
        // They start a reply on it, still dragging: typing holds the order now, and it used to hide
        // the older page, the card being written in with it.
        onNode(replyBox).performTextInput("A reply")
        waitForIdle()
        assertTrue(shown(7), "card 7 is still there")
        onRoot().performTouchInput { up() }
    }

    @Test
    fun anOlderPageThatShowedStaysWhenAHeldCardDropsBelowIt() = runDesktopComposeUiTest(width = 1440, height = 900) {
        fun split(vararg sections: Pair<String, List<FeedItem.Update>>) =
            FakeFeed.state.copy(openThread = many[3], sections = sections.map { (label, items) -> FeedSection(label, items) })
        // Card 1 is an old card, pinned. The owner types in card 4's box, which holds the order.
        state = split("Pinned" to many.take(1), "Today" to many.subList(1, 6))
        show(startAt = "c3")
        onNode(replyBox).performTextInput("A draft")
        waitForIdle()
        // An older page loads and shows below, and they wheel down to it.
        state = split("Pinned" to many.take(1), "Today" to many.subList(1, 6), "Yesterday" to many.subList(6, 12))
        waitForIdle()
        repeat(10) { onRoot().performMouseInput { moveTo(center); scroll(2000f) }; waitForIdle() }
        assertTrue((7..12).any { shown(it) }, "the older page shows")
        // Card 1 is unpinned: it drops to its own day, below the older page. That page used to go
        // back to waiting, gone from under the owner.
        state = split("Today" to many.subList(1, 6), "Yesterday" to many.subList(6, 12), "Last week" to many.take(1))
        waitForIdle()
        assertTrue((7..12).any { shown(it) }, "the older page still shows")
    }

    @Test
    fun aCardFallingToALowerSectionFromTheTopOfTheScreenLeavesTheViewWhereItWas() = runDesktopComposeUiTest(width = 1440, height = 900) {
        fun split(top: List<FeedItem.Update>, rest: List<FeedItem.Update>) =
            FakeFeed.state.copy(openThread = null, sections = listOf(FeedSection("Pinned", top), FeedSection("Today", rest)))
        state = split(cards.take(2), cards.drop(2))
        show(startAt = "c2")
        onNodeWithText("Card number 2").assertIsDisplayed()
        val three = top("Card number 3")
        // Card 2 is unpinned: it falls below cards 3 to 5. The view used to go down with it.
        state = split(cards.take(1), listOf(cards[2], cards[3], cards[4], cards[1]) + cards.drop(5))
        waitForIdle()
        assertEquals(three, top("Card number 3"), "card 3, the first that stayed, is exactly where it was")
    }

    @Test
    fun whenMoreCardsGoUpThanTheyPassTheViewStillStaysWithTheCardsThatDidnt() = runDesktopComposeUiTest(width = 1440, height = 900) {
        state = feed(cards)
        show(startAt = "c2")
        onNodeWithText("Card number 4").assertIsDisplayed()
        val four = top("Card number 4")
        // Replies on cards 2 and 3, the top of the screen: both go up past card 1.
        state = feed(listOf(cards[1], cards[2], cards[0]) + cards.drop(3))
        waitForIdle()
        assertEquals(four, top("Card number 4"), "card 4, the first that stayed, is exactly where it was")
    }
}
