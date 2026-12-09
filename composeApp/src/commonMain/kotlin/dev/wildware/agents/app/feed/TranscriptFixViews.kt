package dev.wildware.agents.app.feed

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Text
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.design.pressable

/*
 * A voice note an agent corrected: the message shows the fixed words and this sits under them. A small
 * "Fixed by <agent>" note (tap it for the words first heard), and Decline and Edit buttons. Saying
 * nothing accepts the fix, so nothing waits on them. Once you act the buttons go; your own edit reads
 * "Edited by you".
 */

/** The note, and while the fix is open its Decline and Edit buttons. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TranscriptFixBar(fix: TranscriptFix?, body: String, modifier: Modifier = Modifier) {
    if (fix == null) return
    val ui = LocalFeedUi.current
    val colors = AgentTheme.colors
    var showOriginal by remember(fix.messageId) { mutableStateOf(false) }
    var editing by remember(fix.messageId) { mutableStateOf(false) }
    var failed by remember(fix.messageId) { mutableStateOf(false) }
    val note = if (fix.byOwner) "Edited by ${fix.editor}" else "Fixed by ${fix.agentName}"
    fun answer(event: ((Boolean) -> Unit) -> FeedEvent) {
        failed = false
        ui?.emit(event { ok -> if (!ok) failed = true })
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        MetaText(
            note + if (showOriginal) " · hide what was heard" else " · see what was heard",
            Modifier.pressable("$note. Show what was heard", AgentTheme.shapes.small, role = Role.Button) { showOriginal = !showOriginal },
            color = colors.textMuted,
        )
        if (showOriginal) {
            MetaText("Heard: ${fix.original}", color = colors.textFaint)
        }
        if (fix.open && (fix.canDecline || fix.canEdit)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (fix.canDecline) AppButton("Decline", ButtonTone.Secondary) { answer { sent -> FeedEvent.DeclineFix(fix.messageId, sent) } }
                if (fix.canEdit) AppButton("Edit", ButtonTone.Secondary) { editing = true }
            }
        }
        if (failed) MetaText("That didn't go through. It may be answered already, or not yours to answer.", color = colors.error)
    }
    if (editing) EditFixDialog(fix, body, onClose = { editing = false }) { text -> answer { sent -> FeedEvent.EditFix(fix.messageId, text, sent) } }
}

/** The fixed words in a box to change, with Cancel and Save. */
@Composable
private fun EditFixDialog(fix: TranscriptFix, body: String, onClose: () -> Unit, save: (String) -> Unit) {
    val colors = AgentTheme.colors
    val words = remember(fix.messageId) { TextFieldState(body) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onClose,
        containerColor = colors.surfaceRaised,
        titleContentColor = colors.text,
        textContentColor = colors.textMuted,
        shape = AgentTheme.shapes.large,
        title = { Text("Edit what you said", style = AgentTheme.type.title) },
        text = { BoxedField("What you said", words, "What you said", "What you said", multiline = true) },
        dismissButton = { AppButton("Cancel", ButtonTone.Secondary) { onClose() } },
        confirmButton = {
            AppButton("Save", ButtonTone.Primary, enabled = words.text.isNotBlank()) {
                save(words.text.toString().trim())
                onClose()
            }
        },
    )
}
