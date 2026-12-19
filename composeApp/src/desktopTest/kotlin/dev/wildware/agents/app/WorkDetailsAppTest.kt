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
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import dev.wildware.agents.CardRef
import dev.wildware.agents.StreamEvent
import dev.wildware.agents.WorkDetailsView
import dev.wildware.agents.WorkLinkView
import dev.wildware.agents.app.design.AccessibilityPrefs
import dev.wildware.agents.app.engine.FeedMapper
import dev.wildware.agents.app.feed.WorkInfo
import dev.wildware.agents.app.feed.WorkStatus
import dev.wildware.agents.app.feed.workSpoken
import dev.wildware.agents.app.session.AppPlatform
import dev.wildware.agents.app.session.MemorySessionStore
import dev.wildware.agents.app.session.SavedSession
import dev.wildware.agents.cardWorkCard
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.ExperimentalTime

/** Size, due date and dependencies on work cards (docs/WORK_DETAILS.md): the chip line and the thread's section. */
@OptIn(ExperimentalTestApi::class, ExperimentalTime::class)
class WorkDetailsAppTest {
    private val server = FakeServer()

    @AfterTest
    fun closeStreams() = server.close()

    @Test
    fun theWorkEventNamesItsCardAndAnOddOneIsIgnored() {
        val event = StreamEvent("card.work", 1, buildJsonObject { putJsonObject("card") { put("kind", "update"); put("id", "u1") }; put("projectId", "p1") })
        assertEquals(CardRef("update", "u1"), cardWorkCard(event))
        assertNull(cardWorkCard(StreamEvent("card.work", 2, buildJsonObject { putJsonObject("card") { put("kind", "update") } })))
        assertNull(cardWorkCard(StreamEvent("card.work", 3, null)))
        assertNull(cardWorkCard(StreamEvent("card.other", 4, event.payload)))
    }

    private val tenth = LocalDate(2026, 12, 10)
    private fun mapper() = FeedMapper("https://dash.test", now = { tenth.atStartOfDayIn(TimeZone.UTC).toEpochMilliseconds() + 3_600_000 }, zone = TimeZone.UTC)

    @Test
    fun aPastDueDateIsLateOnlyWhileTheCardIsOpen() {
        val mapper = mapper()
        mapper.workDetails = mapOf(CardRef("update", "u1") to WorkDetailsView(CardRef("update", "u1"), size = 3, due = "2026-12-09"))
        val open = mapper.workInfo("update", "u1", WorkStatus.InProgress)!!
        assertTrue(open.late)
        assertEquals("Due yesterday", open.dueLabel)
        assertFalse(mapper.workInfo("update", "u1", WorkStatus.Done)!!.late)
        // Not work: nothing to draw, whatever was saved.
        assertNull(mapper.workInfo("update", "u1", null))
        // No details: nothing either.
        assertNull(mapper.workInfo("update", "u2", WorkStatus.Todo))
    }

    @Test
    fun dueLabelsSayTodayTomorrowOrTheDate() {
        val mapper = mapper()
        fun label(due: String) = mapper.run {
            workDetails = mapOf(CardRef("message", "m1") to WorkDetailsView(CardRef("message", "m1"), due = due))
            workInfo("message", "m1", WorkStatus.Todo)!!.dueLabel
        }
        assertEquals("Due today", label("2026-12-10"))
        assertEquals("Due tomorrow", label("2026-12-11"))
        assertEquals("Due 24 December", label("2026-12-24"))
        assertEquals("Due 3 January 2027", label("2027-01-03"))
    }

    @Test
    fun theChipLineCountsOnlyOpenBlockersAndOnlyOnOpenWork() {
        val blockers = listOf(
            dev.wildware.agents.app.feed.WorkLink("update", "u2", "Schema", open = true, status = WorkStatus.Todo),
            dev.wildware.agents.app.feed.WorkLink("update", "u3", "Spec", open = false, status = WorkStatus.Done),
        )
        val work = WorkInfo(size = 5, blockedBy = blockers, openBlockers = 1, dueLabel = "Due today")
        assertEquals("5 points, blocked by 1, due today", workSpoken(work, WorkStatus.Todo))
        // Done work isn't blocked by anything any more.
        assertEquals("5 points, due today", workSpoken(work, WorkStatus.Done))
        assertEquals("", workSpoken(WorkInfo(), WorkStatus.Todo))
    }

    @Test
    fun aPriorityIsSpokenFirstAndNoPriorityAddsNothing() {
        assertEquals("urgent priority, 5 points", workSpoken(WorkInfo(priority = "urgent", size = 5), WorkStatus.Todo))
        assertEquals("low priority", workSpoken(WorkInfo(priority = "low"), WorkStatus.Done))
        assertEquals("5 points", workSpoken(WorkInfo(priority = null, size = 5), WorkStatus.Todo))
    }

    private fun ComposeUiTest.app(width: Int, height: Int) {
        val platform = AppPlatform.inMemory(engine = { server.engine() }, sessions = MemorySessionStore(SavedSession("https://dash.test", "key-1", "Test device")))
        setContent { Box(Modifier.size(width.dp, height.dp)) { AgentsApp(platform, dark = true, accessibility = AccessibilityPrefs()) } }
    }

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

    /** Opens the work card's thread (the first card): its details show only while it is open. */
    private fun ComposeUiTest.openThread() {
        waitForNode(hasText("Confirmed on my side."))
        // The "Reply" under the work card, the first one below its title.
        val title = onNode(hasText("Fixed the unread counts")).fetchSemanticsNode().boundsInRoot.top
        val replies = onAllNodes(hasText("Reply") and hasClickAction())
        val under = replies.fetchSemanticsNodes().withIndex().filter { it.value.boundsInRoot.top > title }.minBy { it.value.boundsInRoot.top }.index
        replies[under].performScrollTo().performClick()
    }

    /** Waits for [method] [path] to be written with [body]; each step writes the same path, so the body tells them apart. */
    private fun expectWrite(method: String, path: String, body: String) {
        val until = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < until) {
            if (synchronized(server.writes) { server.writes.any { it == "$method $path" to body } }) return
            Thread.sleep(25)
        }
        error("no $method $path with $body; writes were ${server.writes}")
    }

    private val details = """{"card":{"kind":"update","id":"u1"},"projectId":"p1","status":"todo","size":3,"due":"2020-01-02",""" +
        """"blockedBy":[{"kind":"message","id":"m-post","projectId":"p1","title":"Why is the Mac build slow?","status":"in_progress","open":true}],""" +
        """"blocks":[],"openBlockers":1,"ready":false}"""

    @Test
    fun aWorkCardShowsItsChipsAndItsThreadChangesSizeAndBlockers() = runDesktopComposeUiTest(width = 1440, height = 1400) {
        server.updates = server.updates.map { if (it.id == "u1") it.copy(status = "todo") else it }
        server.docAnswers["GET /api/work"] = 200 to """{"details":[$details],"sizes":[1,2,3,5,8,13]}"""
        server.docAnswers["GET /api/cards/update/u1/work"] = 200 to details
        server.docAnswers["POST /api/cards/update/u1/work"] = 200 to details.replace("\"size\":3", "\"size\":5")
        server.docAnswers["GET /api/work?q=deploy&limit=20"] = 200 to
            """{"work":[{"card":{"kind":"message","id":"m9"},"projectId":"p1","status":"todo","title":"Deploy the new build"}]}"""
        app(1440, 1400)
        waitForNode(hasText("Fixed the unread counts"))
        // The feed card: size, blocked, late.
        waitForNode(hasContentDescription("Work: 3 points, blocked by 1, due 2 January 2020, late"))
        // Its thread: the details to change.
        openThread()
        waitForNode(hasTestTag("work-details")).performScrollTo()
        // Shut, it is one line; "Change" opens the editor.
        waitForNode(hasText("3 points, blocked by 1, due 2 January 2020, late", substring = true, ignoreCase = true))
        waitForNode(hasTestTag("work-details-toggle") and hasClickAction()).performScrollTo().performClick()
        waitForNode(hasTestTag("work-size-5") and hasClickAction()).performScrollTo().performClick()
        expectWrite("POST", "/api/cards/update/u1/work", """{"size":5}""")
        waitForNode(hasContentDescription("Work: 5 points, blocked by 1, due 2 January 2020, late"))
        // The blocker it waits on is listed, with a way to take it off.
        waitForNode(hasTestTag("work-unlink-m-post") and hasClickAction()).performScrollTo().performClick()
        expectWrite("POST", "/api/cards/update/u1/work", """{"remove":[{"kind":"message","id":"m-post"}]}""")
        // Find another card by its title and add it.
        waitForNode(hasTestTag("work-blocker-search")).performScrollTo().performTextInput("deploy")
        waitForNode(hasTestTag("work-add-m9") and hasClickAction()).performScrollTo().performClick()
        expectWrite("POST", "/api/cards/update/u1/work", """{"add":[{"kind":"message","id":"m9"}]}""")
    }

    @Test
    fun aRefusedChangeSaysSoInTheThread() = runDesktopComposeUiTest(width = 1440, height = 1400) {
        server.updates = server.updates.map { if (it.id == "u1") it.copy(status = "todo") else it }
        server.docAnswers["GET /api/work"] = 200 to """{"details":[$details],"sizes":[1,2,3,5,8,13]}"""
        server.docAnswers["POST /api/cards/update/u1/work"] = 400 to
            """{"error":"invalid_argument","message":"That would make a loop: the card already waits on this one."}"""
        app(1440, 1400)
        waitForNode(hasText("Fixed the unread counts"))
        openThread()
        waitForNode(hasTestTag("work-details-toggle") and hasClickAction()).performScrollTo().performClick()
        waitForNode(hasTestTag("work-size-8") and hasClickAction()).performScrollTo().performClick()
        waitForNode(hasText("That would make a loop", substring = true))
    }
}
