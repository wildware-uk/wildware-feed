package dev.wildware.agents.app.feed

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.wildware.agents.WorkPriorities
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.design.Icons
import dev.wildware.agents.app.design.TextInput
import dev.wildware.agents.app.design.pressable
import kotlinx.coroutines.flow.drop
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.todayIn
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/*
 * Details on work (docs/WORK_DETAILS.md, server migration 089): a size in story points, a due date,
 * and the other work cards a card waits on. One short chip line on the card in the feed; the whole
 * set, to change, at the top of its thread.
 */

/** The sizes a card can have, in story points. */
object WorkSizes {
    val all: List<Int> = listOf(1, 2, 3, 5, 8, 13)
}

private fun priorityLabel(word: String) = word.replaceFirstChar { it.uppercase() }

/** A card at the other end of a link: [open] while its state is todo, in progress or blocked. */
@Immutable
data class WorkLink(val kind: String, val id: String, val title: String, val open: Boolean, val status: WorkStatus?)

/**
 * A work card's details as the app draws them. [openBlockers] counts every open card it waits on,
 * ones this person can't see too; [blockedBy] lists the ones they can. [late] is a due date already
 * past on a card not done.
 */
@Immutable
data class WorkInfo(
    val size: Int? = null,
    /** "urgent", "high", "medium" or "low"; null is none. */
    val priority: String? = null,
    /** YYYY-MM-DD. */
    val due: String? = null,
    /** "Due 12 December", "Due today": what the chip says. */
    val dueLabel: String? = null,
    val late: Boolean = false,
    val blockedBy: List<WorkLink> = emptyList(),
    val blocks: List<WorkLink> = emptyList(),
    val openBlockers: Int = 0,
) {
    /** The open cards waiting on this one. */
    val blocking: Int get() = blocks.count { it.open }
}

/** A work card's details being changed in its thread. */
@Immutable
data class WorkEditState(
    val cardId: String,
    /** The words in the "Waits on" search, and what they found. */
    val query: String = "",
    val results: List<WorkLink> = emptyList(),
    val searching: Boolean = false,
    val saving: Boolean = false,
    val problem: String? = null,
)

/** Its details, when it is a card that can be work. */
val Threaded.work: WorkInfo?
    get() = (this as? FeedItem.Update)?.work ?: (this as? FeedItem.Post)?.work

/** Its work state; null when it is not marked as work. */
val Threaded.workState: WorkStatus?
    get() = (this as? FeedItem.Update)?.status ?: (this as? FeedItem.Post)?.status

private fun points(size: Int) = if (size == 1) "1 pt" else "$size pts"

/** What the chip line reads out: "3 points, blocked by 2, due 12 December, late". Empty when it shows nothing. */
internal fun workSpoken(work: WorkInfo, status: WorkStatus?): String {
    val open = status?.isOpen == true
    return listOfNotNull(
        work.priority?.let { "${it} priority" },
        work.size?.let { if (it == 1) "1 point" else "$it points" },
        work.openBlockers.takeIf { it > 0 && open }?.let { "blocked by $it" },
        work.blocking.takeIf { it > 0 && open }?.let { "blocks $it" },
        work.dueLabel?.replaceFirstChar { it.lowercase() }?.let { if (work.late) "$it, late" else it },
    ).joinToString(", ")
}

/**
 * The one line of work chips on a card in the feed: its size, "Blocked by N" while anything it
 * waits on is open, "Blocks N" while open cards wait on it, and its due date, red once late.
 * Nothing at all when there is nothing to say.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WorkChipLine(work: WorkInfo, status: WorkStatus?, modifier: Modifier = Modifier) {
    val spoken = workSpoken(work, status)
    if (spoken.isEmpty()) return
    val colors = AgentTheme.colors
    val open = status?.isOpen == true
    FlowRow(
        modifier.semantics(mergeDescendants = true) { contentDescription = "Work: $spoken"; testTag = "work-chips" },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        work.priority?.let { WorkChip(priorityLabel(it), if (it == "urgent") colors.error else colors.textMuted, strong = it == "urgent") }
        work.size?.let { WorkChip(points(it), colors.textMuted) }
        if (open && work.openBlockers > 0) WorkChip("Blocked by ${work.openBlockers}", colors.status(WorkStatus.Blocked))
        if (open && work.blocking > 0) WorkChip("Blocks ${work.blocking}", colors.textMuted)
        work.dueLabel?.let { WorkChip(it, if (work.late) colors.error else colors.textMuted, strong = work.late) }
    }
}

@Composable
private fun WorkChip(text: String, color: Color, strong: Boolean = false) {
    val colors = AgentTheme.colors
    val shape = AgentTheme.shapes.pill
    Text(
        text,
        Modifier
            .clip(shape)
            .background(color.copy(alpha = if (colors.isDark) 0.16f else 0.10f))
            .then(if (strong) Modifier.border(1.dp, color.copy(alpha = 0.45f), shape) else Modifier)
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .clearAndSetSemantics { },
        color = color,
        style = AgentTheme.type.meta,
        maxLines = 1,
    )
}

/**
 * At the top of a work card's thread: its size, its due date and the cards it waits on, each to
 * change in place, and the cards waiting on it. Changes need Post on the card's channel; the
 * dashboard's refusal shows here.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalTime::class)
@Composable
fun WorkDetailsSection(item: Threaded, modifier: Modifier = Modifier) {
    val ui = LocalFeedUi.current ?: return
    val status = item.workState ?: return
    val work = item.work ?: WorkInfo()
    val colors = AgentTheme.colors
    // Shut, it is one line: what the card has, and a way to change it. Open, the whole editor.
    var open by rememberSaveable(item.id) { mutableStateOf(false) }
    Column(modifier.fillMaxWidth().semantics { testTag = "work-details" }.padding(horizontal = 4.dp, vertical = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Work details", Modifier.semantics { heading() }, color = colors.textMuted, style = AgentTheme.type.label)
            val said = workSpoken(work, status).replaceFirstChar { it.uppercase() }.ifEmpty { "No priority, size, due date or blockers" }
            MetaText(said, Modifier.weight(1f, fill = false).padding(start = 8.dp), color = if (work.late) colors.error else colors.textFaint)
            AppButton(
                if (open) "Done" else "Change",
                ButtonTone.Quiet,
                Modifier.padding(start = 4.dp).semantics { testTag = "work-details-toggle" },
            ) { open = !open }
        }
        if (open) WorkDetailsEditor(item, status, work, ui)
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalTime::class)
@Composable
private fun WorkDetailsEditor(item: Threaded, status: WorkStatus, work: WorkInfo, ui: FeedUi) {
    val colors = AgentTheme.colors
    // Read on its own, so the rest of the feed changing doesn't redraw this.
    val editing = remember(ui, item.id) { derivedStateOf { ui.state.workEdit?.takeIf { it.cardId == item.id } } }
    val edit = editing.value
    DisposableEffect(item.id) { onDispose { ui.emit(FeedEvent.CloseWorkEdit(item.id)) } }
    Column(Modifier.fillMaxWidth()) {

        DetailRow("Priority") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                (WorkPriorities.all.map { it as String? } + null).forEach { word ->
                    val chosen = work.priority == word
                    Choice(word?.let(::priorityLabel) ?: "None", word?.let { "$it priority" } ?: "No priority", chosen, Modifier.semantics { testTag = "work-priority-${word ?: "none"}" }) {
                        if (!chosen) ui.emit(FeedEvent.SetWorkPriority(item.id, word))
                    }
                }
            }
        }

        DetailRow("Size") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                (WorkSizes.all.map { it as Int? } + null).forEach { size ->
                    val chosen = work.size == size
                    val label = size?.toString() ?: "None"
                    val spoken = size?.let { if (it == 1) "1 point" else "$it points" } ?: "No size"
                    Choice(label, spoken, chosen, Modifier.semantics { testTag = "work-size-${size ?: "none"}" }) {
                        if (!chosen) ui.emit(FeedEvent.SetWorkSize(item.id, size))
                    }
                }
            }
        }

        DetailRow("Due") {
            val today = Clock.System.todayIn(TimeZone.currentSystemDefault())
            val typed = rememberTextFieldState(work.due.orEmpty())
            LaunchedEffect(work.due) { if (typed.text.toString() != work.due.orEmpty()) typed.setTextAndPlaceCursorAtEnd(work.due.orEmpty()) }
            val setTyped = {
                val text = typed.text.toString().trim()
                when {
                    text.isEmpty() -> if (work.due != null) ui.emit(FeedEvent.SetWorkDue(item.id, null))
                    runCatching { LocalDate.parse(text) }.isSuccess -> if (text != work.due) ui.emit(FeedEvent.SetWorkDue(item.id, text))
                    else -> ui.toast = "Write the date as YYYY-MM-DD, like $today."
                }
            }
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextInput(
                        typed,
                        label = "Due date, as year-month-day",
                        placeholder = "YYYY-MM-DD",
                        modifier = Modifier.width(132.dp).boxed().semantics { testTag = "work-due-input" },
                        onSubmit = setTyped,
                        maxLength = 10,
                    )
                    AppButton("Set", ButtonTone.Secondary, Modifier.padding(start = 6.dp), onClick = setTyped)
                    if (work.late) MetaText("Late", Modifier.padding(start = 8.dp), color = colors.error)
                }
                FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("Today" to today, "Tomorrow" to today.plus(DatePeriod(days = 1)), "In a week" to today.plus(DatePeriod(days = 7))).forEach { (label, day) ->
                        AppButton(label, ButtonTone.Quiet) { ui.emit(FeedEvent.SetWorkDue(item.id, day.toString())) }
                    }
                    if (work.due != null) AppButton("Clear", ButtonTone.Quiet) { ui.emit(FeedEvent.SetWorkDue(item.id, null)) }
                }
            }
        }

        DetailRow("Waits on") {
            Column {
                if (work.openBlockers > work.blockedBy.count { it.open }) {
                    val hidden = work.openBlockers - work.blockedBy.count { it.open }
                    MetaText("$hidden more open in channels you can't read", Modifier.padding(bottom = 4.dp), color = colors.textMuted)
                }
                work.blockedBy.forEach { link ->
                    LinkRow(link, ui) { ui.emit(FeedEvent.SetBlocker(item.id, link.kind, link.id, add = false)) }
                }
                BlockerSearch(item.id, work, edit, ui)
            }
        }

        if (work.blocks.isNotEmpty()) {
            DetailRow("Blocks") {
                Column { work.blocks.forEach { link -> LinkRow(link, ui, remove = null) } }
            }
        }

        edit?.problem?.let { MetaText(it, Modifier.padding(top = 4.dp), color = colors.error) }
        if (edit?.saving == true) MetaText("Saving…", Modifier.padding(top = 2.dp))
        if (status.isOpen && work.openBlockers == 0 && work.blockedBy.isNotEmpty()) {
            MetaText("Everything it waits on is done: ready to pick up.", Modifier.padding(top = 4.dp), color = colors.textMuted)
        }
    }
}

@Composable
private fun DetailRow(label: String, content: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.Top) {
        MetaText(label, Modifier.width(72.dp).padding(top = 6.dp), color = AgentTheme.colors.textMuted)
        Column(Modifier.weight(1f)) { content() }
    }
}

@Composable
private fun Choice(label: String, spoken: String, chosen: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = AgentTheme.colors
    val shape = AgentTheme.shapes.pill
    Text(
        label,
        modifier
            .clip(shape)
            .background(if (chosen) colors.accent else Color.Transparent)
            .border(1.dp, if (chosen) colors.accent else colors.border, shape)
            .semantics { selected = chosen }
            .pressable(spoken, shape, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        color = if (chosen) colors.onAccent else colors.text,
        style = AgentTheme.type.label,
        maxLines = 1,
    )
}

/** A linked card: its title and state, opened by a tap; [remove] takes the link off when given. */
@Composable
private fun LinkRow(link: WorkLink, ui: FeedUi, remove: (() -> Unit)?) {
    val colors = AgentTheme.colors
    val state = link.status?.label ?: if (link.open) "Open" else "Done"
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier
                .weight(1f)
                .clip(AgentTheme.shapes.small)
                .pressable("Open ${link.title}, $state", AgentTheme.shapes.small) { ui.openAlone(link.id) }
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            link.status?.let { StatusChip(it, Modifier.padding(end = 8.dp)) }
            Text(
                link.title,
                color = if (link.open) colors.text else colors.textMuted,
                style = AgentTheme.type.body,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (remove != null) IconAction(Icons.Close, "Stop waiting on ${link.title}", Modifier.semantics { testTag = "work-unlink-${link.id}" }, iconSize = 15.dp, onClick = remove)
    }
}

/** "Add a card it waits on": a search over work cards by title, a tap adds one. */
@Composable
private fun BlockerSearch(cardId: String, work: WorkInfo, edit: WorkEditState?, ui: FeedUi) {
    val colors = AgentTheme.colors
    val query = rememberTextFieldState(edit?.query.orEmpty())
    LaunchedEffect(cardId) {
        snapshotFlow { query.text.toString() }.drop(1).collect { ui.emit(FeedEvent.SearchWork(cardId, it)) }
    }
    // The search empties once a card is added: the box follows.
    LaunchedEffect(edit?.query) { if (edit != null && edit.query.isEmpty() && query.text.isNotEmpty()) query.setTextAndPlaceCursorAtEnd("") }
    Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Search, null, tint = colors.textFaint, modifier = Modifier.size(15.dp))
        TextInput(
            query,
            label = "Find a work card this waits on",
            placeholder = "Add a card it waits on…",
            modifier = Modifier.weight(1f).padding(start = 6.dp).boxed().semantics { testTag = "work-blocker-search" },
        )
    }
    if (edit == null || edit.query.isBlank()) return
    val taken = work.blockedBy.mapTo(HashSet()) { it.id }
    val found = edit.results.filter { it.id !in taken }
    when {
        edit.searching && found.isEmpty() -> MetaText("Looking…", Modifier.padding(top = 4.dp))
        found.isEmpty() -> MetaText("No work cards match.", Modifier.padding(top = 4.dp))
    }
    found.forEach { link ->
        Row(
            Modifier
                .fillMaxWidth()
                .clip(AgentTheme.shapes.small)
                .pressable("Waits on ${link.title}", AgentTheme.shapes.small, role = Role.Button) {
                    ui.emit(FeedEvent.SetBlocker(cardId, link.kind, link.id, add = true))
                }
                .semantics { testTag = "work-add-${link.id}" }
                .padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Plus, null, tint = colors.accent, modifier = Modifier.size(14.dp))
            Text(link.title, Modifier.padding(start = 6.dp).weight(1f), color = colors.text, style = AgentTheme.type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
            link.status?.let { MetaText(it.label, Modifier.padding(start = 6.dp)) }
        }
    }
}

@Composable
private fun Modifier.boxed(): Modifier {
    val colors = AgentTheme.colors
    val shape = AgentTheme.shapes.medium
    return this.clip(shape).border(1.dp, colors.border, shape).padding(horizontal = 10.dp, vertical = 6.dp)
}
