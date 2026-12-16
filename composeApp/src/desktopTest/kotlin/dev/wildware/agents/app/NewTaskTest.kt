package dev.wildware.agents.app

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import dev.wildware.agents.NewTask
import dev.wildware.agents.TaskCreated
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.feed.FakeFeed
import dev.wildware.agents.app.feed.FeedEvent
import dev.wildware.agents.app.feed.FeedScreen
import dev.wildware.agents.app.feed.NewTaskModel
import dev.wildware.agents.app.feed.PendingFile
import dev.wildware.agents.app.feed.ScreenPreview
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipeDown
import dev.wildware.agents.app.feed.BackSwipe
import dev.wildware.agents.app.feed.LocalSystemBack
import dev.wildware.agents.app.feed.SystemBack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The "New task" form: what it holds, when it can be created, and what it says when details don't save. */
@OptIn(ExperimentalTestApi::class)
class NewTaskTest {
    private fun model() = NewTaskModel("garden", "Garden", sendKey = "k1")

    private class Sent {
        var task: NewTask? = null
        var key: String? = null
        var finish: ((Result<TaskCreated>) -> Unit)? = null
        val send: (NewTask, List<PendingFile>, String, (Result<TaskCreated>) -> Unit) -> Unit = { t, _, k, done -> task = t; key = k; finish = done }
    }

    @Test
    fun createIsOffUntilTheTitleHasWords() {
        val m = model()
        assertFalse(m.canCreate)
        m.title.setTextAndPlaceCursorAtEnd("   ")
        assertFalse(m.canCreate, "spaces are not a title")
        m.title.setTextAndPlaceCursorAtEnd("Fix login")
        assertTrue(m.canCreate)
    }

    @Test
    fun aBlankTitleSendsNothing() {
        val m = model()
        val sent = Sent()
        m.create(sent.send) {}
        assertNull(sent.task)
    }

    @Test
    fun aDateThatIsNotADateBlocksCreate() {
        val m = model()
        m.title.setTextAndPlaceCursorAtEnd("T")
        m.due.setTextAndPlaceCursorAtEnd("next friday")
        assertTrue(m.dueInvalid)
        assertFalse(m.canCreate)
        m.due.setTextAndPlaceCursorAtEnd("2026-12-31")
        assertTrue(m.canCreate)
    }

    @Test
    fun statusSizeDueAndAssigneesGoThrough() {
        val m = model()
        m.title.setTextAndPlaceCursorAtEnd("Fix login")
        m.description.setTextAndPlaceCursorAtEnd("It fails on Safari.")
        m.status = "in_progress"
        m.size = 8
        m.due.setTextAndPlaceCursorAtEnd("2026-12-31")
        m.assignees.addAll(listOf("member:p1", "agent:a1"))
        val sent = Sent()
        var closed = false
        m.create(sent.send) { closed = true }
        assertEquals(
            NewTask("Fix login", "It fails on Safari.", "in_progress", listOf("member:p1", "agent:a1"), 8, "2026-12-31"),
            sent.task,
        )
        assertEquals("k1", sent.key)
        assertTrue(m.creating)
        assertFalse(m.canCreate, "no second post while one is going")
        sent.finish!!(Result.success(TaskCreated("m1")))
        assertTrue(closed)
    }

    @Test
    fun theDefaultsAreToDoNoSizeNoDue() {
        val m = model()
        m.title.setTextAndPlaceCursorAtEnd("T")
        val sent = Sent()
        m.create(sent.send) {}
        assertEquals(NewTask("T", "", "todo", emptyList(), null, null), sent.task)
    }

    @Test
    fun detailsThatDidNotSaveKeepTheFormOpenAndSaySo() {
        val m = model()
        m.title.setTextAndPlaceCursorAtEnd("T")
        val sent = Sent()
        var closed = false
        m.create(sent.send) { closed = true }
        sent.finish!!(Result.success(TaskCreated("m1", listOf("assignees", "size"))))
        assertFalse(closed, "not closed quietly")
        val said = assertNotNull(m.error)
        assertTrue("posted" in said && "assignees, size" in said && "didn't save" in said, said)
        assertTrue(m.posted)
        assertFalse(m.canCreate, "the post is up: Create can't post it again")
        assertFalse(m.dirty, "closing a posted task doesn't ask to discard it")
    }

    @Test
    fun aPostThatFailedKeepsEveryWordAndCanBeTriedAgain() {
        val m = model()
        m.title.setTextAndPlaceCursorAtEnd("T")
        m.description.setTextAndPlaceCursorAtEnd("Words")
        val sent = Sent()
        m.create(sent.send) {}
        sent.finish!!(Result.failure(IllegalStateException("offline")))
        assertTrue("wasn't posted" in m.error.orEmpty())
        assertEquals("Words", m.description.text.toString())
        assertTrue(m.canCreate)
        val again = Sent()
        m.create(again.send) {}
        assertEquals("k1", again.key, "the same key, so a post that did land is not stored twice")
    }

    @Test
    fun theDiscardPromptIsOnlyForAFormWithSomethingWritten() {
        val m = model()
        assertFalse(m.dirty)
        m.description.setTextAndPlaceCursorAtEnd("notes")
        assertTrue(m.dirty)
        val t = model()
        t.title.setTextAndPlaceCursorAtEnd("a")
        assertTrue(t.dirty)
    }

    private fun ComposeUiTest.waitFor(matcher: SemanticsMatcher) {
        try {
            waitUntil(timeoutMillis = 10_000) { onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        } catch (timeout: Throwable) {
            throw AssertionError("never saw ${matcher.description}; the screen had:\n" + onRoot().printToString(), timeout)
        }
    }

    private fun ComposeUiTest.waitGone(matcher: SemanticsMatcher) {
        try {
            waitUntil(timeoutMillis = 10_000) { onAllNodes(matcher).fetchSemanticsNodes().isEmpty() }
        } catch (timeout: Throwable) {
            throw AssertionError("still saw ${matcher.description}; the screen had:\n" + onRoot().printToString(), timeout)
        }
    }

    private fun ComposeUiTest.has(matcher: SemanticsMatcher) = onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()

    private fun ComposeUiTest.screen(shown: androidx.compose.runtime.MutableState<dev.wildware.agents.app.feed.FeedState>, events: MutableList<FeedEvent>) {
        setContent { AgentTheme(dark = true) { FeedScreen(shown, preview = ScreenPreview()) { events += it } } }
    }

    private fun ComposeUiTest.type(tag: String, words: String) =
        onNode(hasAnyAncestor(hasTestTag(tag)) and hasSetTextAction()).performTextInput(words)

    @Test
    fun theButtonOpensTheFormAndCreateSendsWhatWasChosen() = runDesktopComposeUiTest(1440, 900) {
        val events = mutableListOf<FeedEvent>()
        screen(mutableStateOf(FakeFeed.state), events)
        waitFor(hasTestTag("new-task-button"))
        onAllNodes(hasTestTag("new-task-button"))[0].performClick()
        waitFor(hasTestTag("new-task-modal"))
        val pane = onAllNodes(hasTestTag("new-task-modal"))[0].fetchSemanticsNode().config.getOrNull(SemanticsProperties.PaneTitle)
        assertEquals("New task", pane)
        // Create is off until there is a title: a press on it does nothing, and the form stays.
        onAllNodes(hasTestTag("new-task-create"))[0].performClick()
        waitForIdle()
        assertTrue(events.none { it is FeedEvent.CreateTask }, "nothing sent with no title")
        assertTrue(has(hasTestTag("new-task-modal")), "the form is still open")
        type("new-task-title", "Fix login")
        onAllNodes(hasTestTag("new-task-size-5"))[0].performClick()
        onAllNodes(hasTestTag("new-task-status-in_progress"))[0].performClick()
        onAllNodes(hasTestTag("new-task-create"))[0].performClick()
        waitUntil(timeoutMillis = 10_000) { events.any { it is FeedEvent.CreateTask } }
        val sent = events.filterIsInstance<FeedEvent.CreateTask>().single()
        assertEquals(NewTask("Fix login", "", "in_progress", emptyList(), 5, null), sent.task)
        // It went up well: the form closes.
        sent.result(Result.success(TaskCreated("m1")))
        waitGone(hasTestTag("new-task-modal"))
    }

    @Test
    fun aTaskWithDetailsMissingStaysOpenAndSaysSo() = runDesktopComposeUiTest(1440, 900) {
        val events = mutableListOf<FeedEvent>()
        screen(mutableStateOf(FakeFeed.state), events)
        waitFor(hasTestTag("new-task-button"))
        onAllNodes(hasTestTag("new-task-button"))[0].performClick()
        waitFor(hasTestTag("new-task-modal"))
        type("new-task-title", "Fix login")
        onAllNodes(hasTestTag("new-task-create"))[0].performClick()
        waitUntil(timeoutMillis = 10_000) { events.any { it is FeedEvent.CreateTask } }
        events.filterIsInstance<FeedEvent.CreateTask>().single().result(Result.success(TaskCreated("m1", listOf("assignees"))))
        waitFor(hasTestTag("new-task-error"))
        assertTrue(has(hasText("posted", substring = true) and hasText("didn't save", substring = true)))
        assertTrue(has(hasTestTag("new-task-modal")), "not closed silently")
    }

    @Test
    fun closingAnEmptyFormJustClosesAndAWrittenOneAsksFirst() = runDesktopComposeUiTest(1440, 900) {
        screen(mutableStateOf(FakeFeed.state), mutableListOf())
        waitFor(hasTestTag("new-task-button"))
        onAllNodes(hasTestTag("new-task-button"))[0].performClick()
        waitFor(hasTestTag("new-task-modal"))
        onAllNodes(hasTestTag("new-task-cancel"))[0].performClick()
        waitGone(hasTestTag("new-task-modal"))
        assertFalse(has(hasText("Discard task?")))

        onAllNodes(hasTestTag("new-task-button"))[0].performClick()
        waitFor(hasTestTag("new-task-modal"))
        type("new-task-title", "Half done")
        onAllNodes(hasTestTag("new-task-cancel"))[0].performClick()
        waitFor(hasText("Discard task?"))
        assertTrue(has(hasTestTag("new-task-modal")), "still there while it asks")
        onAllNodes(hasTestTag("new-task-keep"))[0].performClick()
        waitGone(hasText("Discard task?"))
        assertTrue(has(hasTestTag("new-task-modal")))
        onAllNodes(hasTestTag("new-task-cancel"))[0].performClick()
        waitFor(hasText("Discard task?"))
        onAllNodes(hasTestTag("new-task-discard"))[0].performClick()
        waitGone(hasTestTag("new-task-modal"))
    }

    private val modal = hasTestTag("new-task-modal")
    private val picker = SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Assign")

    private fun ComposeUiTest.press(tag: String) = onAllNodes(hasTestTag(tag))[0].performClick()

    private fun ComposeUiTest.open() {
        waitFor(hasTestTag("new-task-button"))
        press("new-task-button")
        waitFor(modal)
    }

    @Test
    fun aFormBeingSentCannotBeClosed() = runDesktopComposeUiTest(1440, 900) {
        val events = mutableListOf<FeedEvent>()
        screen(mutableStateOf(FakeFeed.state), events)
        open()
        type("new-task-title", "Fix login")
        press("new-task-create")
        waitUntil(timeoutMillis = 10_000) { events.any { it is FeedEvent.CreateTask } }
        press("new-task-cancel")
        onNodeWithContentDescription("Close new task", useUnmergedTree = false).performClick()
        onAllNodes(hasSetTextAction() and hasAnyAncestor(hasTestTag("new-task-title")))[0].performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertTrue(has(modal), "still open: the post is on its way")
        assertFalse(has(hasText("Discard task?")), "nothing to discard: it can't be taken back")
        // The failure is said, in the form that is still there.
        events.filterIsInstance<FeedEvent.CreateTask>().single().result(Result.failure(IllegalStateException("offline")))
        waitFor(hasTestTag("new-task-error"))
    }

    @Test
    fun aLateSuccessLeavesANewerFormOpen() = runDesktopComposeUiTest(1440, 900) {
        val events = mutableListOf<FeedEvent>()
        screen(mutableStateOf(FakeFeed.state), events)
        open()
        type("new-task-title", "First")
        press("new-task-create")
        waitUntil(timeoutMillis = 10_000) { events.any { it is FeedEvent.CreateTask } }
        // Under the dimmed screen, so asked for directly: a second form takes the first one's place.
        onAllNodes(hasTestTag("new-task-button"))[0].performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
        events.filterIsInstance<FeedEvent.CreateTask>().single().result(Result.success(TaskCreated("m1")))
        waitForIdle()
        assertTrue(has(modal), "the newer form is not the one that was sent")
    }

    @Test
    fun escapeInTheDescriptionReachesTheForm() = runDesktopComposeUiTest(1440, 900) {
        screen(mutableStateOf(FakeFeed.state), mutableListOf())
        open()
        type("new-task-description", "notes")
        onNode(hasAnyAncestor(hasTestTag("new-task-description")) and hasSetTextAction()).performKeyInput { pressKey(Key.Escape) }
        waitFor(hasText("Discard task?"))
    }

    /** Stands in for Android's back. */
    private class FakeBack : SystemBack {
        override val ownsLeftEdge = false
        var back: () -> Unit = {}

        @Composable
        override fun Handler(enabled: Boolean, onProgress: (BackSwipe) -> Unit, onCancel: () -> Unit, onBack: () -> Unit) {
            back = onBack
        }
    }

    @Test
    fun backClosesTheAssignPickerBeforeTheForm() = runDesktopComposeUiTest(390, 844) {
        val system = FakeBack()
        val shown = mutableStateOf(FakeFeed.state.copy(openThread = null))
        setContent { CompositionLocalProvider(LocalSystemBack provides system) { AgentTheme(dark = true) { FeedScreen(shown, preview = ScreenPreview()) { } } } }
        open()
        press("new-task-assign")
        waitFor(picker)
        system.back()
        waitGone(picker)
        assertTrue(has(modal), "only the picker closed")
        system.back()
        waitGone(modal)
    }

    @Test
    fun aSheetSwipedDownAndKeptComesBackUp() = runDesktopComposeUiTest(390, 844) {
        screen(mutableStateOf(FakeFeed.state.copy(openThread = null)), mutableListOf())
        open()
        type("new-task-title", "Half done")
        waitForIdle()
        fun top() = onNode(modal).fetchSemanticsNode().boundsInRoot.top
        val before = top()
        onNode(hasText("New task") and hasAnyAncestor(modal)).performTouchInput { swipeDown(startY = centerY, endY = centerY + 400f) }
        waitFor(hasText("Discard task?"))
        press("new-task-keep")
        waitGone(hasText("Discard task?"))
        waitForIdle()
        assertEquals(before, top())
    }

    @Test
    fun noButtonWhereThereIsNoSingleChannel() = runDesktopComposeUiTest(1440, 900) {
        val shown = mutableStateOf(FakeFeed.state.copy(current = FakeFeed.state.current.copy(slug = null)))
        setContent { AgentTheme(dark = true) { FeedScreen(shown, preview = ScreenPreview()) { } } }
        waitForIdle()
        assertFalse(has(hasTestTag("new-task-button")))
    }
}
