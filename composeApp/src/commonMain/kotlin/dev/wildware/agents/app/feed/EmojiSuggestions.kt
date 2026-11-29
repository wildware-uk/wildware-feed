package dev.wildware.agents.app.feed

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import dev.wildware.agents.Emoji
import dev.wildware.agents.RecentEmoji
import dev.wildware.agents.app.design.AgentTheme

/** The emoji picked lately on this device, for the message box to offer first. Null: kept in memory only. */
val LocalRecentEmoji = staticCompositionLocalOf<RecentEmoji?> { null }

/**
 * The emoji list above a message box, for a `:name` being typed: each emoji with its `:name:`.
 * Arrows move, Enter or Tab picks, Escape closes; a tap picks on a phone.
 */
@Composable
fun EmojiList(choices: List<Emoji.Match>, selected: Int, onPick: (Emoji.Match) -> Unit, modifier: Modifier = Modifier) {
    val colors = AgentTheme.colors
    SuggestionList(
        choices, selected, "${choices.size} emoji",
        spoken = { "Emoji ${it.name.replace('_', ' ')}" },
        onPick = onPick, modifier = modifier,
    ) { choice ->
        Text(choice.emoji, style = AgentTheme.type.body)
        Text(":${choice.name}:", Modifier.padding(start = 10.dp), color = colors.text, style = AgentTheme.type.label)
    }
}

/**
 * Typing the `:` that closes a known `:name:` turns it into the emoji at once, and [onUse] is told
 * which. Only a single typed character counts: a paste, a draft put back or dictated words are kept
 * as they are.
 */
internal class EmojiOnClose(private val onUse: (String) -> Unit) : InputTransformation {
    override fun TextFieldBuffer.transformInput() {
        if (!selection.collapsed || length != originalText.length + 1) return
        val cursor = selection.end
        val closed = Emoji.closedAt(asCharSequence(), cursor) ?: return
        replace(closed.start, cursor, closed.emoji)
        selection = TextRange(closed.start + closed.emoji.length)
        onUse(closed.emoji)
    }
}
