package dev.wildware.agents.app.feed

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.wildware.agents.PlainText
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.design.Icons

/*
 * Live statuses on threads (docs/THREAD_STATUS.md): pinned at the top of a thread, and the newest
 * as one line on its card in the feed. Both draw only what the card already holds, so a status
 * changing redraws that one card and nothing else.
 */

/** The status as plain words on one line: "Rover · Blocked: waiting on the Heroku key". */
internal fun statusSummary(status: LiveStatus): String =
    "${status.agent.name} · ${status.state.label}: ${statusWords(status.text)}"

/** A status's markdown as plain text, on one line. */
internal fun statusWords(markdown: String): String =
    PlainText.fromMarkdown(markdown).replace(Regex("\\s+"), " ").trim()

/** The colour a state is drawn in: blocked stands out, waiting is the owner's colour, done is calm. */
@Composable
private fun stateColor(state: LiveState): Color {
    val colors = AgentTheme.colors
    return when (state) {
        LiveState.Working -> colors.accent
        LiveState.Blocked -> colors.error
        LiveState.Waiting -> colors.waiting
        LiveState.Done -> colors.success
    }
}

/** A small shape per state, so it reads without colour. */
private fun stateIcon(state: LiveState) = when (state) {
    LiveState.Working -> Icons.Clock
    LiveState.Blocked -> Icons.Close
    LiveState.Waiting -> Icons.Clock
    LiveState.Done -> Icons.Check
}

@Composable
private fun StateChip(state: LiveState, modifier: Modifier = Modifier) {
    val colors = AgentTheme.colors
    val c = stateColor(state)
    val strong = state == LiveState.Blocked
    Row(
        modifier
            .clip(AgentTheme.shapes.pill)
            .background(if (strong) c else c.copy(alpha = if (colors.isDark) 0.16f else 0.10f))
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val fg = if (strong) Color.White else c
        Icon(stateIcon(state), contentDescription = null, tint = fg, modifier = Modifier.size(11.dp))
        Text(state.label.uppercase(), Modifier.padding(start = 4.dp), color = fg, style = AgentTheme.type.overline, maxLines = 1)
    }
}

/**
 * The newest status on a card in the feed, as one line: who, its state and its words. A card with
 * none draws nothing.
 */
@Composable
internal fun CardStatusLine(statuses: List<LiveStatus>, modifier: Modifier = Modifier) {
    val newest = statuses.firstOrNull() ?: return
    val colors = AgentTheme.colors
    val c = stateColor(newest.state)
    val more = statuses.size - 1
    val spoken = "Live status: " + statusSummary(newest) + ", ${newest.updated}" + if (more > 0) ", and $more more" else ""
    Row(
        modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = spoken },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(stateIcon(newest.state), contentDescription = null, tint = c, modifier = Modifier.size(12.dp).clearAndSetSemantics { })
        Text(
            "${newest.agent.name} · ${newest.state.label}: ${statusWords(newest.text)}",
            Modifier.padding(start = 6.dp).weight(1f, fill = false).clearAndSetSemantics { },
            color = if (newest.state == LiveState.Blocked) c else colors.textMuted,
            style = AgentTheme.type.label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (more > 0) MetaText("+$more", Modifier.padding(start = 6.dp).clearAndSetSemantics { })
    }
}

/**
 * Every agent's status on a thread, pinned at its top: avatar and name, a state chip, the words and
 * when it last changed. The owner clears one with its ×.
 */
@Composable
internal fun PinnedStatuses(item: Threaded, modifier: Modifier = Modifier) {
    if (item.statuses.isEmpty()) return
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item.statuses.forEach { status -> key(status.agent.id) { PinnedStatus(status) } }
    }
}

@Composable
private fun PinnedStatus(status: LiveStatus) {
    val colors = AgentTheme.colors
    val ui = LocalFeedUi.current
    val shape = AgentTheme.shapes.medium
    val blocked = status.state == LiveState.Blocked
    val edge = if (blocked) colors.error else colors.border
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (blocked) colors.error.copy(alpha = if (colors.isDark) 0.12f else 0.06f) else colors.surfaceSunken)
            .border(1.dp, edge, shape)
            .padding(start = 10.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
    ) {
        Avatar(Author.AgentAuthor(status.agent), 24.dp, Modifier.clearAndSetSemantics { })
        Column(Modifier.padding(start = 8.dp).weight(1f)) {
            Row(
                Modifier.semantics(mergeDescendants = true) {
                    contentDescription = "${status.agent.name}, ${status.state.label}, ${status.updated}"
                },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    status.agent.name,
                    Modifier.weight(1f, fill = false).clearAndSetSemantics { },
                    color = colors.text,
                    style = AgentTheme.type.label.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(8.dp))
                StateChip(status.state, Modifier.clearAndSetSemantics { })
                TimeText(status.updated, status.updatedDetail, Modifier.padding(start = 8.dp).clearAndSetSemantics { })
            }
            Spacer(Modifier.size(2.dp))
            MarkdownBody(status.text)
        }
        if (ui != null) {
            IconAction(Icons.Close, "Clear ${status.agent.name}'s status", iconSize = 14.dp) {
                ui.emit(FeedEvent.ClearStatus(status.cardKind, status.cardId, status.agent.id))
            }
        }
    }
}
