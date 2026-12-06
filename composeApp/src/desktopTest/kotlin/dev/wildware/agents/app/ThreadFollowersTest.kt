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
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import dev.wildware.agents.CardKinds
import dev.wildware.agents.CardRef
import dev.wildware.agents.ResponderOther
import dev.wildware.agents.ResponderView
import dev.wildware.agents.StreamEvent
import dev.wildware.agents.threadFollowersCard
import dev.wildware.agents.app.design.AccessibilityPrefs
import dev.wildware.agents.app.session.AppPlatform
import dev.wildware.agents.app.session.MemorySessionStore
import dev.wildware.agents.app.session.SavedSession
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Who hears a thread (docs/THREAD_FOLLOWERS.md): the list under "Handled by", adding and removing. */
@OptIn(ExperimentalTestApi::class)
class ThreadFollowersTest {
    private val server = FakeServer()

    @AfterTest
    fun closeStreams() = server.close()

    @Test
    fun theFollowersEventNamesItsCardAndAnOddOneIsIgnored() {
        val card = threadFollowersCard(StreamEvent("thread.followers", 1, buildJsonObject { put("kind", "update"); put("id", "u1") }))
        assertEquals(CardRef("update", "u1"), card)
        assertNull(threadFollowersCard(StreamEvent("thread.followers", 2, buildJsonObject { put("kind", "update") })))
        assertNull(threadFollowersCard(StreamEvent("thread.followers", 3, null)))
        assertNull(threadFollowersCard(StreamEvent("thread.somethingnew", 4, buildJsonObject { put("kind", "update"); put("id", "u1") })))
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

    private fun waitForWrite(method: String, path: String): String {
        val until = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < until) {
            server.wrote(method, path)?.let { return it }
            Thread.sleep(25)
        }
        error("no $method $path; writes were ${server.writes}")
    }

    @Test
    fun theListShowsWhoHearsTheThreadAndTheOwnerAddsAndRemoves() = runDesktopComposeUiTest(width = 1440, height = 1400) {
        server.responders = listOf(ResponderView(CardRef(CardKinds.Update, "u1"), "a2", "scout", listOf(ResponderOther("a1", "forge"))))
        server.followers = """{"card":{"kind":"update","id":"u1"},"followers":[""" +
            """{"agentId":"a2","name":"scout","via":"thread","canRemove":true},""" +
            """{"agentId":"a3","name":"pixel","via":"channel","canRemove":false}],"candidates":[""" +
            """{"agentId":"a1","name":"forge","canRead":true}]}"""
        app(1440, 1400)
        waitForNode(hasText("Fixed the unread counts"))
        waitForNode(hasTestTag("thread-followers-link") and hasClickAction()).performScrollTo().performClick()
        waitForNode(hasText("Follows this thread"))
        waitForNode(hasText("Hears it through its channel"))
        // Only a thread-level follower can be taken off.
        assertTrue(onAllNodes(hasTestTag("remove-pixel")).fetchSemanticsNodes().isEmpty(), "a channel agent has no remove")
        waitForNode(hasTestTag("remove-scout") and hasClickAction()).performClick()
        assertEquals("""{"follows":false}""", waitForWrite("PUT", "/api/cards/update/u1/agents/a2"))
        waitForNode(hasTestTag("add-forge") and hasClickAction()).performClick()
        assertEquals("""{"follows":true}""", waitForWrite("PUT", "/api/cards/update/u1/agents/a1"))
    }
}
