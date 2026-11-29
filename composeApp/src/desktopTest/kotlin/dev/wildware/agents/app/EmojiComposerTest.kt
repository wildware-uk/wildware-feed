package dev.wildware.agents.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.feed.FakeFeed
import dev.wildware.agents.app.feed.FeedScreen
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Typing :name in a message box offers emoji, and a finished :name: turns into its emoji. */
@OptIn(ExperimentalTestApi::class)
class EmojiComposerTest {
    private val box = hasContentDescription("Message") and hasSetTextAction()
    private val list = hasContentDescription("emoji", substring = true) and SemanticsMatcher("is a list") {
        SemanticsProperties.CollectionInfo in it.config
    }
    private fun row(name: String): SemanticsMatcher = hasContentDescription("Emoji $name")

    private fun ComposeUiTest.feed(width: Int = 1440) = setContent {
        AgentTheme(dark = true) { Box(Modifier.size(width.dp, 900.dp)) { FeedScreen(FakeFeed.state) } }
    }

    private fun ComposeUiTest.typed(): String =
        onNode(box).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun ComposeUiTest.listShown() = onAllNodes(list).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun aColonAndTwoLettersOpenTheListAndEnterPicks() = runComposeUiTest {
        feed()
        onNode(box).performTextInput("great :t")
        assertTrue(!listShown(), "one letter opens nothing")
        onNode(box).performTextInput("a")
        assertTrue(listShown())
        onNode(box).performKeyInput { pressKey(Key.Enter) }
        assertEquals("great 🎉", typed())
        assertTrue(!listShown(), "closed once picked")
    }

    @Test
    fun arrowsMoveAndTabPicks() = runComposeUiTest {
        feed()
        onNode(box).performTextInput(":thumbs")
        onNode(box).performKeyInput { pressKey(Key.DirectionDown) }
        onNode(box).performKeyInput { pressKey(Key.Tab) }
        assertEquals("👎", typed())
    }

    @Test
    fun escapeOrASpaceClosesTheList() = runComposeUiTest {
        feed()
        onNode(box).performTextInput("hi :ro")
        onNode(box).performKeyInput { pressKey(Key.Escape) }
        assertTrue(!listShown())
        assertEquals("hi :ro", typed())
        onNode(box).performTextInput(" and :fi")
        assertTrue(listShown())
        onNode(box).performTextInput(" ")
        assertTrue(!listShown())
    }

    @Test
    fun theClosingColonTurnsANameIntoItsEmoji() = runComposeUiTest {
        feed()
        onNode(box).performTextInput("ship it :rocket")
        onNode(box).performTextInput(":")
        assertEquals("ship it 🚀", typed())
        onNode(box).performTextInput(" :nope")
        onNode(box).performTextInput(":")
        assertEquals("ship it 🚀 :nope:", typed())
    }

    @Test
    fun onAPhoneATapPicks() = runComposeUiTest {
        feed(width = 390)
        onNode(box).performClick()
        onNode(box).performTextInput("yes :white_check")
        onAllNodes(row("white check mark")).onFirst().performClick()
        assertEquals("yes ✅", typed())
    }

    @Test
    fun mentionsStillWork() = runComposeUiTest {
        feed()
        onNode(box).performTextInput(":tada")
        onNode(box).performTextInput(": thanks @sc")
        onNode(box).performKeyInput { pressKey(Key.Enter) }
        assertEquals(":tada: thanks @scout ", typed())
    }
}
