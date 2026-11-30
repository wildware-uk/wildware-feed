package dev.wildware.agents.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import dev.wildware.agents.CardKinds
import dev.wildware.agents.CardRef
import dev.wildware.agents.ProjectSummary
import dev.wildware.agents.ProjectView
import dev.wildware.agents.RequestCard
import dev.wildware.agents.RequestView
import dev.wildware.agents.ResponderOther
import dev.wildware.agents.ResponderView
import dev.wildware.agents.StreamStatus
import dev.wildware.agents.UpdateCard
import dev.wildware.agents.UpdateView
import dev.wildware.agents.app.design.AccessibilityPrefs
import dev.wildware.agents.app.engine.FeedMapper
import dev.wildware.agents.app.feed.FeedItem
import dev.wildware.agents.app.feed.handlerSpoken
import dev.wildware.agents.app.feed.cardShowsHandler
import dev.wildware.agents.app.feed.Agent
import dev.wildware.agents.app.feed.Author
import dev.wildware.agents.app.feed.Presence
import dev.wildware.agents.app.feed.Project
import dev.wildware.agents.app.feed.ThreadHandler
import dev.wildware.agents.app.session.AppPlatform
import dev.wildware.agents.app.session.MemorySessionStore
import dev.wildware.agents.app.session.SavedSession
import kotlinx.datetime.TimeZone
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import dev.wildware.agents.FeedState as EngineFeed

/** Who handles each thread (docs/THREAD_RESPONDER.md): what a card and a thread say, and handing it over. */
@OptIn(ExperimentalTestApi::class)
class ThreadHandlerTest {
    private val server = FakeServer()

    @AfterTest
    fun closeStreams() = server.close()

    // ---- what the mapper makes of it ----------------------------------------------------------

    private val noon = 1_795_003_200_000L
    private val mapper = FeedMapper("https://dash.test/", now = { noon }, zone = TimeZone.UTC)
    private val mega = ProjectSummary(ProjectView(id = "p1", slug = "mega", name = "Mega"), waiting = 0, unread = 0)

    private fun update(responder: ResponderView?) = UpdateCard(
        update = UpdateView(id = "u1", seq = 1, projectId = "p1", agentId = "rover", title = "Deploy", body = "Shipping", createdAt = noon - 3_600_000),
        agentName = "Rover", projectName = "Mega", isNew = false, activityAt = noon - 3_600_000,
        replies = emptyList(), unread = 0, tags = emptyList(), fields = emptyList(), apps = emptyList(), responder = responder,
    )

    private fun mapped(vararg cards: UpdateCard, requests: List<RequestCard> = emptyList()): List<FeedItem> {
        val feed = EngineFeed(null, null, StreamStatus.Live, true, false, false, requests, emptyList(), cards.toList(), 0, false, emptyList())
        return mapper.map(feed, listOf(mega), emptyList(), emptyList(), null).sections.flatMap { it.items }
    }

    @Test
    fun aCardSaysWhichAgentHandlesItsThreadAndWhoElseIsThere() {
        val view = ResponderView(CardRef(CardKinds.Update, "u1"), "rover", "Rover", listOf(ResponderOther("scout", "Scout"), ResponderOther("pixel", "Pixel")))
        val item = mapped(update(view)).single() as FeedItem.Update
        val handler = item.handler!!
        assertEquals("Rover", handler.agent?.name)
        assertEquals(listOf("Scout", "Pixel"), handler.others.map { it.name })
        assertTrue(handler.canHandOver)
        assertEquals("Handled by Rover, also here: Scout and Pixel", handlerSpoken(handler))
    }

    @Test
    fun aThreadNoAgentHasYetSaysSoAndOneNotReadYetSaysNothing() {
        val nobody = mapped(update(ResponderView(CardRef(CardKinds.Update, "u1")))).single() as FeedItem.Update
        assertNull(nobody.handler!!.agent)
        assertEquals("No agent has this yet", handlerSpoken(nobody.handler!!))
        val unread = mapped(update(null)).single() as FeedItem.Update
        assertNull(unread.handler)
    }

    @Test
    fun aCardHidesTheChipWhenItsOwnAgentHandlesIt() {
        val own = mapped(update(ResponderView(CardRef(CardKinds.Update, "u1"), "rover", "Rover"))).single() as FeedItem.Update
        assertFalse(cardShowsHandler(own), "the header already names rover")
        val other = mapped(update(ResponderView(CardRef(CardKinds.Update, "u1"), "scout", "Scout"))).single() as FeedItem.Update
        assertTrue(cardShowsHandler(other))
        val nobody = mapped(update(ResponderView(CardRef(CardKinds.Update, "u1")))).single() as FeedItem.Update
        assertFalse(cardShowsHandler(nobody), "an agent's own card with no agent on it shows nothing")
    }

    @Test
    fun aPersonsPostShowsNoAgentYetOrWhoeverHandlesIt() {
        val post = FeedItem.Post("m1", "9:41", Author.Owner("You"), Project("p1", "mega", unread = 0, hue = 0, slug = "mega"), "Anyone free?")
        assertTrue(cardShowsHandler(post.copy(handler = ThreadHandler(agent = null))))
        assertTrue(cardShowsHandler(post.copy(handler = ThreadHandler(Agent("a1", "forge", "Agent", Presence.Online, hue = 0)))))
        assertFalse(cardShowsHandler(post), "nothing read yet")
    }

    @Test
    fun aQuestionShowsWhoHandlesItButCantBeHandedOver() {
        val request = RequestCard(
            request = RequestView(id = "r1", seq = 2, agentId = "rover", projectId = "p1", kind = "buttons", question = "Ship it?", options = listOf("Yes", "No"), expiresAt = noon + 3_600_000),
            agentName = "Rover", projectName = "Mega", discussion = emptyList(), unread = 0, sending = false, tags = emptyList(), fields = emptyList(),
            responder = ResponderView(CardRef(CardKinds.Request, "r1"), "rover", "Rover"),
        )
        val question = mapped(requests = listOf(request)).filterIsInstance<FeedItem.Question>().single()
        assertEquals("Rover", question.handler?.agent?.name)
        assertFalse(question.handler!!.canHandOver)
    }

    // ---- on screen ----------------------------------------------------------------------------

    private fun ComposeUiTest.app(width: Int = 1440, height: Int = 900) {
        val platform = AppPlatform.inMemory(engine = { server.engine() }, sessions = MemorySessionStore(SavedSession("https://dash.test", "key-1", "Test device")))
        setContent { Box(Modifier.size(width.dp, height.dp)) { AgentsApp(platform, dark = true, accessibility = AccessibilityPrefs()) } }
    }

    /** Waits in real time: the engine answers a tap on its own threads, not on the test's clock. */
    private fun ComposeUiTest.waitForNode(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        val until = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < until) {
            waitForIdle()
            if (onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()) return onAllNodes(matcher).onFirst()
            Thread.sleep(25)
        }
        val screens = onAllNodes(isRoot()).fetchSemanticsNodes().indices.joinToString("\n") { onAllNodes(isRoot())[it].printToString() }
        throw AssertionError("never saw ${matcher.description}; the screen had:\n$screens")
    }

    private fun waitForWrite(method: String, path: String): String {
        val until = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < until) {
            server.wrote(method, path)?.let { return it }
            Thread.sleep(25)
        }
        error("no $method $path; writes were ${server.writes}")
    }

    private fun handedOverOnU1() {
        // forge wrote u1; scout was handed it, so the card names scout.
        server.responders = listOf(ResponderView(CardRef(CardKinds.Update, "u1"), "a2", "scout", listOf(ResponderOther("a1", "forge"))))
        server.assignees = """{"card":{"kind":"update","id":"u1"},"assignees":[""" +
            """{"principal":"member:founder","kind":"person","id":"founder","name":"Shaun","handle":"shaun"},""" +
            """{"principal":"agent:a2","kind":"agent","id":"a2","name":"scout"}],"candidates":[""" +
            """{"principal":"member:founder","kind":"person","id":"founder","name":"Shaun","handle":"shaun","canRead":true},""" +
            """{"principal":"agent:a1","kind":"agent","id":"a1","name":"forge","canRead":true},""" +
            """{"principal":"agent:a2","kind":"agent","id":"a2","name":"scout","canRead":true}],"max":5}"""
    }

    private fun ComposeUiTest.handOverToForge() {
        // Only agents are listed; the one handling it now is marked.
        waitForNode(hasText("Hand over to"))
        waitForNode(hasText("Handling it now"))
        assertTrue(onAllNodes(hasText("Shaun")).fetchSemanticsNodes().isEmpty(), "people are not in the hand-over list")
        waitForNode(hasContentDescription("Hand over to forge") and hasClickAction()).performClick()
        // Forge becomes the one agent assigned; Shaun stays.
        assertEquals("""{"assignees":["member:founder","agent:a1"],"mode":"set"}""", waitForWrite("POST", "/api/cards/update/u1/assignees"))
    }

    // Tall windows: the channel composer floats over the end of the feed by design, and the list's
    // bottom padding lets a person scroll anything above it. performScrollTo stops once a node is
    // inside the list's viewport, which includes the strip under the composer, so in a short window
    // the tap would land on the composer.
    @Test
    fun theThreadSaysWhoHandlesItAndATapHandsItOverKeepingThePeople() = runDesktopComposeUiTest(width = 1440, height = 1400) {
        handedOverOnU1()
        app(1440, 1400)
        waitForNode(hasText("Fixed the unread counts"))
        // On a wide screen the thread shows under its card, and says who handles it at its top.
        waitForNode(hasTestTag("thread-handler") and hasContentDescription("Handled by scout, also here: forge. Hand over") and hasClickAction())
            .performScrollTo().performClick()
        handOverToForge()
    }

    @Test
    fun onAPhoneTheCardChipSaysWhoHandlesItAndOpensTheList() = runDesktopComposeUiTest(width = 390, height = 1400) {
        handedOverOnU1()
        app(390, 1400)
        waitForNode(hasText("Fixed the unread counts"))
        waitForNode(hasTestTag("handler-chip") and hasContentDescription("Handled by scout, also here: forge. Hand over") and hasClickAction())
            .performScrollTo().performClick()
        handOverToForge()
    }
}
