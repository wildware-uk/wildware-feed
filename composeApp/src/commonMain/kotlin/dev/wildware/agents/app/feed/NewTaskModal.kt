package dev.wildware.agents.app.feed

import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import dev.wildware.agents.CardKinds
import dev.wildware.agents.WorkPriorities
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.design.Icons
import dev.wildware.agents.app.design.TextInput
import dev.wildware.agents.app.design.gesture.DismissDrag
import dev.wildware.agents.app.design.gesture.swipeDownToDismiss
import kotlin.math.roundToInt
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.todayIn

/*
 * "New task": a title, an optional description, and who, what state, how big and by when, made in
 * one place instead of a post and then four changes to it. A sheet from the bottom on a phone, a
 * dialog in the middle wider. Create posts the task; Escape, ×, a tap outside and system back close
 * it, asking "Discard task?" first when something is written.
 */

/** The open "New task" form, if any: over the feed or the board, under menus and pickers. */
@Composable
internal fun NewTaskHost(ui: FeedUi, phone: Boolean, safeArea: SafeArea) {
    val motion = AgentTheme.motion
    Presence(ui.newTask, fadeIn(motion.fast()), fadeOut(motion.normal())) { model ->
        val panel = if (phone) {
            Modifier.animateEnterExit(enter = slideInVertically(motion.settle()) { it }, exit = slideOutVertically(motion.normal()) { it })
        } else {
            Modifier.animateEnterExit(enter = scaleIn(motion.settle(), initialScale = 0.96f), exit = scaleOut(motion.fast(), targetScale = 0.98f))
        }
        NewTaskModal(ui, model, phone, safeArea, panel)
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalTime::class)
@Composable
private fun NewTaskModal(ui: FeedUi, model: NewTaskModel, phone: Boolean, safeArea: SafeArea, panel: Modifier) {
    val colors = AgentTheme.colors
    val close = { ui.closeNewTask() }
    val create = { model.create(send = { task, files, key, done -> ui.emit(FeedEvent.CreateTask(model.channel, task, files, key, done)) }, onDone = { if (ui.newTask === model) ui.closeNewTask(force = true) }) }
    val titleFocus = remember { FocusRequester() }
    LaunchedEffect(model) { runCatching { titleFocus.requestFocus() } }
    val drag = remember { DismissDrag() }
    var letGoAt by remember { mutableFloatStateOf(0f) }
    val shape = if (phone) RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp) else AgentTheme.shapes.large
    val people = ui.state.team.people
    val agents = ui.state.mentionable
    val candidates = remember(people, agents) {
        people.filter { !it.removed }.map { Assignee("member:${it.id}", it.name, isAgent = false, handle = it.handle, hue = it.id.length % 6) } +
            agents.filter { it.kind == MentionKind.Agent && it.id != null }.map { Assignee("agent:${it.id}", it.name, isAgent = true, hue = it.hue) }
    }
    Box(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val tall = maxHeight
            Scrim({ 0.45f }, "Close new task", close)
            Column(
                panel
                    .align(if (phone) Alignment.BottomCenter else Alignment.Center)
                    .then(
                        if (phone) {
                            Modifier.fillMaxWidth().heightIn(max = tall - safeArea.top - 24.dp)
                                .offset { IntOffset(0, maxOf(drag.offsetPx, letGoAt).roundToInt()) }
                        } else {
                            Modifier.padding(24.dp).widthIn(max = 640.dp).fillMaxWidth().heightIn(max = tall - 48.dp)
                        },
                    )
                    .lift(AgentTheme.elevation.overlay, shape)
                    .clip(shape)
                    .background(colors.surfaceRaised)
                    .then(if (phone) Modifier else Modifier.border(1.dp, colors.borderStrong, shape))
                    .semantics { paneTitle = "New task"; testTag = "new-task-modal" }
                    // A tap on the panel's bare parts is the panel's, not the dimmed screen's under it.
                    .pointerInput(Unit) { detectTapGestures { } }
                    .focusable()
                    .onKeyEvent { e ->
                        when {
                            e.type != KeyEventType.KeyDown -> false
                            e.key == Key.Escape -> { close(); true }
                            (e.key == Key.Enter || e.key == Key.NumPadEnter) && (e.isCtrlPressed || e.isMetaPressed) -> { create(); true }
                            else -> false
                        }
                    },
            ) {
                Column(
                    if (phone) {
                        Modifier.fillMaxWidth().swipeDownToDismiss(drag) {
                            // The sheet leaves from where it was let go only if it does leave.
                            if (!model.dirty && !model.creating) letGoAt = drag.offsetPx
                            close()
                        }
                    } else {
                        Modifier.fillMaxWidth()
                    },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (phone) DragHandle()
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = if (phone) 0.dp else 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "New task",
                            Modifier.semantics { heading() },
                            color = colors.text,
                            style = AgentTheme.type.bodyStrong,
                        )
                        MetaText("in ${model.channelName}", Modifier.weight(1f).padding(start = 8.dp))
                        IconAction(Icons.Close, "Close new task", tint = if (model.creating) colors.textFaint else colors.textMuted, onClick = close)
                    }
                }
                Column(
                    Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Spacer(Modifier.height(2.dp))
                    BoxedField(
                        "Title",
                        model.title,
                        spoken = "Task title",
                        placeholder = "What needs doing?",
                        onSubmit = create,
                        maxLength = 200,
                        focus = titleFocus,
                        modifier = Modifier.semantics { testTag = "new-task-title" },
                    )
                    Column {
                        MetaText("DESCRIPTION", style = AgentTheme.type.overline, color = colors.textMuted)
                        Spacer(Modifier.height(6.dp))
                        Composer(
                            placeholder = "Details, @mentions, files (optional)",
                            onSend = { _, _ -> create() },
                            label = "Task description",
                            form = FormBox(model.description, model.files),
                            modifier = Modifier.semantics { testTag = "new-task-description" },
                        )
                    }
                    Field("Assign") {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            model.assignees.forEach { principal ->
                                val name = candidates.firstOrNull { it.principal == principal }?.name ?: principal.substringAfter(':')
                                Chip("$name ×", selected = true, Modifier.semantics { testTag = "new-task-assignee-$name" }) { model.assignees.remove(principal) }
                            }
                            AppButton(
                                if (model.assignees.isEmpty()) "Choose" else "Change",
                                ButtonTone.Secondary,
                                Modifier.semantics { testTag = "new-task-assign" },
                            ) { model.picking = true }
                        }
                    }
                    Field("Status") {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(WorkStatus.Todo, WorkStatus.InProgress).forEach { s ->
                                Chip(s.label, selected = model.status == s.wire, Modifier.semantics { testTag = "new-task-status-${s.wire}" }) { model.status = s.wire }
                            }
                        }
                    }
                    Field("Size") {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            (listOf<Int?>(null) + WorkSizes.all).forEach { size ->
                                Chip(size?.toString() ?: "None", selected = model.size == size, Modifier.semantics { testTag = "new-task-size-${size ?: "none"}" }) { model.size = size }
                            }
                        }
                    }
                    Field("Priority") {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            (listOf<String?>(null) + WorkPriorities.all).forEach { word ->
                                Chip(word?.replaceFirstChar { it.uppercase() } ?: "None", selected = model.priority == word, Modifier.semantics { testTag = "new-task-priority-${word ?: "none"}" }) { model.priority = word }
                            }
                        }
                    }
                    Field("Due") {
                        val today = Clock.System.todayIn(TimeZone.currentSystemDefault())
                        Column {
                            BoxedField(
                                "Due date, as year-month-day",
                                model.due,
                                spoken = "Due date, as year-month-day",
                                placeholder = "YYYY-MM-DD",
                                maxLength = 10,
                                modifier = Modifier.widthIn(max = 180.dp).semantics { testTag = "new-task-due" },
                            )
                            if (model.dueInvalid) MetaText("Write the date as YYYY-MM-DD, like $today.", Modifier.padding(top = 4.dp), color = colors.error)
                            FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf("Today" to today, "Tomorrow" to today.plus(DatePeriod(days = 1)), "In a week" to today.plus(DatePeriod(days = 7))).forEach { (label, day) ->
                                    AppButton(label, ButtonTone.Quiet) { model.due.setTextAndPlaceCursorAtEnd(day.toString()) }
                                }
                                if (model.due.text.isNotEmpty()) AppButton("Clear", ButtonTone.Quiet) { model.due.setTextAndPlaceCursorAtEnd("") }
                            }
                        }
                    }
                    model.error?.let {
                        MetaText(
                            it,
                            Modifier.semantics { liveRegion = LiveRegionMode.Polite; testTag = "new-task-error" },
                            color = colors.error,
                            style = AgentTheme.type.body,
                        )
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 12.dp + if (phone) safeArea.bottom else 0.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (model.posted) {
                        AppButton("Close", ButtonTone.Primary, Modifier.semantics { testTag = "new-task-close" }) { ui.closeNewTask(force = true) }
                    } else {
                        AppButton("Cancel", ButtonTone.Quiet, Modifier.semantics { testTag = "new-task-cancel" }, enabled = !model.creating, onClick = close)
                        AppButton(
                            if (model.creating) "Creating…" else "Create",
                            ButtonTone.Primary,
                            Modifier.semantics { testTag = "new-task-create" },
                            enabled = model.canCreate,
                            onClick = create,
                        )
                    }
                }
            }
        }
        if (model.picking) {
            AssignPickerPanel(
                AssignState(
                    kind = CardKinds.Message,
                    id = "new-task",
                    title = "New task",
                    loaded = true,
                    assigned = model.assignees.mapNotNull { p -> candidates.firstOrNull { it.principal == p } },
                    candidates = candidates,
                ),
                safeArea,
                close = { model.picking = false },
                onSave = { chosen ->
                    model.assignees.clear()
                    model.assignees.addAll(chosen)
                    model.picking = false
                },
            )
        }
        if (model.confirmingDiscard) DiscardTaskConfirm(model, ui)
    }
}

@Composable
private fun Field(label: String, content: @Composable () -> Unit) {
    Column {
        MetaText(label.uppercase(), style = AgentTheme.type.overline, color = AgentTheme.colors.textMuted)
        Spacer(Modifier.height(6.dp))
        content()
    }
}

/** "Discard task?": asked before closing a form with something written in it. */
@Composable
private fun DiscardTaskConfirm(model: NewTaskModel, ui: FeedUi) {
    val colors = AgentTheme.colors
    androidx.compose.material3.AlertDialog(
        onDismissRequest = { model.confirmingDiscard = false },
        containerColor = colors.surfaceRaised,
        titleContentColor = colors.text,
        textContentColor = colors.textMuted,
        shape = AgentTheme.shapes.large,
        title = { Text("Discard task?", style = AgentTheme.type.title) },
        text = { Text("What you wrote is lost.", style = AgentTheme.type.body) },
        dismissButton = { AppButton("Keep editing", ButtonTone.Secondary, Modifier.semantics { testTag = "new-task-keep" }) { model.confirmingDiscard = false } },
        confirmButton = { AppButton("Discard", ButtonTone.Destructive, Modifier.semantics { testTag = "new-task-discard" }, enabled = !model.creating) { ui.closeNewTask(force = true) } },
    )
}

/** One instance, so the button's arguments are the same every time and the header's redraws skip it. */
private val NewTaskButtonTag = Modifier.semantics { testTag = "new-task-button" }

/**
 * "New task" in a channel's header, on its feed and its board. Only where there is a single channel
 * to post into (the header asks); a button with its words where there is room, a plus where there isn't.
 */
@Composable
internal fun NewTaskButton(ui: FeedUi, compact: Boolean, modifier: Modifier = Modifier) {
    if (compact) {
        IconAction(Icons.Plus, "New task", modifier.then(NewTaskButtonTag)) { ui.openNewTask() }
    } else {
        AppButton("New task", ButtonTone.Secondary, modifier.then(NewTaskButtonTag).height(32.dp), icon = Icons.Plus) { ui.openNewTask() }
    }
}
