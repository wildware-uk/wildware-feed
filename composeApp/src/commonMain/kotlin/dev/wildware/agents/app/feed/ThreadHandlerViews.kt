package dev.wildware.agents.app.feed

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.design.Icons
import dev.wildware.agents.app.design.pressable

/*
 * Who handles each thread (docs/THREAD_RESPONDER.md): the one agent expected to answer it. A small
 * chip on the card in the feed, "Handled by" at the top of the thread, and a short list of agents
 * to hand it to. Both draw only what the card already holds, so a hand-over redraws that one card.
 */

/** "Handled by Rover", and who else is there: what the chip and the header say to a screen reader. */
internal fun handlerSpoken(handler: ThreadHandler): String {
    val who = handler.agent?.let { "Handled by ${it.name}" } ?: "No agent has this yet"
    val also = handler.others.takeIf { it.isNotEmpty() }?.let { ", also here: " + names(it.map { a -> a.name }) }.orEmpty()
    return who + also
}

/** "Scout", "Scout and Pixel", "Scout, Pixel and Forge". */
internal fun names(all: List<String>): String = when (all.size) {
    0 -> ""
    1 -> all[0]
    else -> all.dropLast(1).joinToString(", ") + " and " + all.last()
}

/**
 * Whether a card in the feed shows its handler chip. Not when the agent that wrote it handles it:
 * the header already names it. Yes when another agent does, and on a person's post no agent has
 * yet ("No agent yet"), so that is plain on the card too. The thread's header always says.
 */
internal fun cardShowsHandler(item: Threaded): Boolean {
    val handler = item.handler ?: return false
    val author = (item.starter as? Author.AgentAuthor)?.agent?.id
    return when (val agent = handler.agent) {
        null -> author == null && handler.canHandOver
        else -> agent.id != author
    }
}

/**
 * The card's line under its header: who handles its thread as a small chip (see
 * [cardShowsHandler]), then the newest live status. Nothing at all when there is neither. A tap on
 * the chip opens the hand-over list.
 */
@Composable
internal fun CardHandlerLine(item: Threaded, modifier: Modifier = Modifier) {
    val chip = cardShowsHandler(item)
    if (!chip && item.statuses.isEmpty()) return
    val ui = LocalFeedUi.current
    val handOver = remember(ui, item.id) { { ui?.emit(FeedEvent.HandOver(item.id)); Unit } }
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        item.handler?.takeIf { chip }?.let { h ->
            HandlerChip(h, onClick = handOver.takeIf { h.canHandOver && ui != null }, Modifier.padding(end = 8.dp))
        }
        CardStatusLine(item.statuses, Modifier.weight(1f))
    }
}

/** The agent handling a thread: its avatar and name in a quiet outlined pill; "No agent yet" when none does. */
@Composable
internal fun HandlerChip(handler: ThreadHandler, onClick: (() -> Unit)?, modifier: Modifier = Modifier) {
    val agent = handler.agent
    val colors = AgentTheme.colors
    val shape = AgentTheme.shapes.pill
    val spoken = handlerSpoken(handler)
    // The pill stays small; a press still gets the full-size target around it.
    Box(
        modifier
            .then(
                if (onClick != null) Modifier.pressable("$spoken. Hand over", shape, onClick = onClick)
                else Modifier.semantics { contentDescription = spoken },
            )
            .semantics { testTag = "handler-chip" },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.clip(shape).border(1.dp, colors.border, shape).padding(start = if (agent != null) 3.dp else 8.dp, end = 8.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (agent != null) Avatar(Author.AgentAuthor(agent), 16.dp, Modifier.clearAndSetSemantics { })
            Text(
                agent?.name ?: "No agent yet",
                Modifier.padding(start = if (agent != null) 5.dp else 0.dp).clearAndSetSemantics { },
                color = colors.textMuted,
                style = AgentTheme.type.label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * The top of a thread: "Handled by Rover" with its avatar, then "Also here: Scout and Pixel". A tap
 * opens the hand-over list, where the thread can be handed over. Nothing before the dashboard says.
 */
@Composable
internal fun ThreadHandlerHeader(item: Threaded, modifier: Modifier = Modifier, details: Boolean = true) {
    Column(modifier) {
        HandledByRow(item)
        // Questions have no agent list: the question's own asker is who hears it.
        if (item !is FeedItem.Question) ThreadFollowersLink(item)
        // Work: its size, due date and what it waits on, to change here (docs/WORK_DETAILS.md).
        if (details && item.workState != null) WorkDetailsSection(item, Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun HandledByRow(item: Threaded, modifier: Modifier = Modifier) {
    val handler = item.handler ?: return
    val agent = handler.agent
    // A question nobody answers yet can't be handed over either: nothing to say.
    if (agent == null && !handler.canHandOver) return
    val colors = AgentTheme.colors
    val ui = LocalFeedUi.current
    val handOver = remember(ui, item.id) { { ui?.emit(FeedEvent.HandOver(item.id)); Unit } }
    val canPress = handler.canHandOver && ui != null
    val shape = AgentTheme.shapes.small
    val spoken = handlerSpoken(handler)
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .then(
                if (canPress) Modifier.pressable("$spoken. Hand over", shape, onClick = handOver)
                else Modifier.semantics { contentDescription = spoken },
            )
            .semantics { testTag = "thread-handler" }
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (agent != null) Avatar(Author.AgentAuthor(agent), 22.dp, Modifier.clearAndSetSemantics { })
        Column(Modifier.padding(start = if (agent != null) 8.dp else 0.dp).weight(1f).clearAndSetSemantics { }) {
            Text(
                buildAnnotatedString {
                    if (agent == null) {
                        append("No agent has this yet")
                    } else {
                        append("Handled by ")
                        withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = colors.text)) { append(agent.name) }
                    }
                },
                color = colors.textMuted,
                style = AgentTheme.type.label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (handler.others.isNotEmpty()) MetaText("Also here: " + names(handler.others.map { it.name }))
        }
        if (canPress) MetaText(if (agent == null) "Choose" else "Hand over", Modifier.padding(start = 8.dp).clearAndSetSemantics { }, color = colors.accent)
    }
}

/**
 * The hand-over list: the team's agents that can read the channel, the one handling it now marked.
 * Picking one hands the thread to it at once (it becomes the card's agent assignee; people assigned
 * stay). Escape or a tap outside closes it.
 */
@Composable
fun HandOverPicker(ui: FeedUi, state: AssignState, safeArea: SafeArea) {
    val colors = AgentTheme.colors
    val close = { ui.emit(FeedEvent.CloseAssign) }
    val agents = state.candidates.filter { it.isAgent }
    PickerPanel("Hand over", safeArea, close) {
        Text("Hand over to", Modifier.padding(horizontal = 16.dp).semantics { heading() }, color = colors.text, style = AgentTheme.type.label)
        MetaText(state.title, Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
        Text(
            "They answer this thread from now on, until someone @names another agent.",
            Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            color = colors.textFaint,
            style = AgentTheme.type.meta,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        when {
            !state.loaded -> MetaText("Loading…", Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            agents.isEmpty() -> MetaText("No agents on this team yet.", Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
            items(agents, key = { it.principal }) { a ->
                val now = a.principal == state.current
                val can = a.canRead && !now && !state.saving
                Row(
                    Modifier
                        .fillMaxWidth()
                        .semantics { selected = now }
                        .then(
                            if (can) Modifier.pressable("Hand over to ${a.name}", AgentTheme.shapes.small, role = Role.Button) { ui.emit(FeedEvent.HandTo(a.principal)) }
                            else if (!a.canRead) Modifier.alpha(0.5f) else Modifier,
                        )
                        .semantics { testTag = "hand-to-${a.name}" }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Avatar(assigneeAuthor(a), 24.dp)
                    Column(Modifier.padding(start = 10.dp).weight(1f)) {
                        Text(a.name, color = colors.text, style = AgentTheme.type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        MetaText(
                            when {
                                now -> "Handling it now"
                                !a.canRead -> "Can't read this channel"
                                else -> "Agent"
                            },
                        )
                    }
                    if (now) Icon(Icons.Check, null, tint = colors.accent, modifier = Modifier.size(18.dp))
                }
            }
        }
        state.problem?.let { MetaText(it, Modifier.padding(horizontal = 16.dp, vertical = 6.dp), color = colors.error) }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            MetaText(if (state.saving) "Handing over…" else "", Modifier.weight(1f))
            PickerButton("Cancel", primary = false, onClick = close)
        }
    }
}
