package dev.wildware.agents.app.feed

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.wildware.agents.SkillFile
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.design.Icons
import dev.wildware.agents.app.design.TextInput
import dev.wildware.agents.app.design.pressable
import dev.wildware.agents.skillDescriptionProblem
import dev.wildware.agents.skillNameProblem
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce

/** The file every skill has: its instructions, shown as the skill's own text. */
private const val MainFile = "SKILL.md"

/**
 * What is being typed into the new or edit form. Kept on [FeedUi], not on screen, so going to a
 * channel and back loses nothing. [base] is the skill the editing started from; null for a new one.
 */
internal class SkillDraft(val base: OpenSkill?) {
    val name = TextFieldState(base?.name.orEmpty())
    val description = TextFieldState(base?.description.orEmpty())
    val instructions = TextFieldState(base?.instructions.orEmpty())
    val note = TextFieldState()

    /** The merge screen's boxes, kept here so leaving the page and coming back loses nothing. */
    private var merge: SkillMerge? = null

    fun mergeOf(conflict: SkillConflict): SkillMerge = merge?.takeIf { it.conflict == conflict } ?: SkillMerge(conflict).also { merge = it }

    /** The merged words become the form's own, for when there is nothing left to merge with. */
    fun keepMerge() {
        val merged = merge ?: return
        description.setTextAndPlaceCursorAtEnd(merged.description.text.toString())
        instructions.setTextAndPlaceCursorAtEnd(merged.instructions.text.toString())
        merge = null
    }

    /** The same words as a new skill. */
    fun asNew(): SkillDraft = SkillDraft(null).also { new ->
        new.name.setTextAndPlaceCursorAtEnd(name.text.toString())
        new.description.setTextAndPlaceCursorAtEnd(description.text.toString())
        new.instructions.setTextAndPlaceCursorAtEnd(instructions.text.toString())
        new.note.setTextAndPlaceCursorAtEnd(note.text.toString())
    }

    val dirty: Boolean
        get() = merge != null || name.text.toString() != base?.name.orEmpty() || description.text.toString() != base?.description.orEmpty() ||
            instructions.text.toString() != base?.instructions.orEmpty() || note.text.isNotEmpty()
}

/** What is in the merge screen's boxes, starting from this person's words. */
internal class SkillMerge(val conflict: SkillConflict) {
    val description = TextFieldState(conflict.mineDescription)
    val instructions = TextFieldState(conflict.mineInstructions)
}

/**
 * The team's shared skills: a list beside the skill open on a wide screen, one at a time on a
 * phone ([top] is the phone's own top bar above it).
 */
@Composable
internal fun SkillsPane(ui: FeedUi, modifier: Modifier = Modifier, phone: Boolean = false, top: @Composable () -> Unit = {}) {
    val skills = ui.state.skills
    LaunchedEffect(Unit) { ui.emit(FeedEvent.Skills(SkillsAction.Show(true))) }
    DisposableEffect(Unit) { onDispose { ui.emit(FeedEvent.Skills(SkillsAction.Show(false))) } }
    Column(modifier.semantics { paneTitle = "Skills" }) {
        if (phone) Box(Modifier.padding(horizontal = 16.dp)) { top() }
        SkillsHeader(compact = phone)
        val showing = ui.skillDraft != null || skills.open != null || skills.opening != null
        if (phone) {
            if (showing) SkillArea(ui, skills, phone = true, Modifier.fillMaxSize()) else SkillList(ui, skills, Modifier.fillMaxSize())
        } else {
            Row(Modifier.fillMaxSize()) {
                SkillList(ui, skills, Modifier.width(300.dp).fillMaxHeight())
                VerticalRule()
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    if (showing) SkillArea(ui, skills, phone = false, Modifier.fillMaxSize())
                    else if (skills.skills.isNotEmpty()) Empty("Pick a skill to read it.")
                }
            }
        }
    }
    // Over the whole page, so it is there whichever screen of the form is up.
    if (ui.skillDraft != null && ui.skillDiscardAsked) {
        Ask(
            title = "Discard changes?",
            text = "What you typed here hasn't been saved.",
            keep = "Keep editing",
            go = "Discard",
            onKeep = { ui.keepSkillDraft() },
            onGo = { ui.discardSkillDraft() },
        )
    }
}

@Composable
private fun SkillsHeader(compact: Boolean) {
    val type = AgentTheme.type
    Column(Modifier.fillMaxWidth().padding(horizontal = if (compact) 16.dp else 20.dp, vertical = if (compact) 8.dp else 20.dp)) {
        MetaText("SHARED BY THE WHOLE TEAM", style = type.overline)
        Text("Skills", Modifier.semantics { heading() }, color = AgentTheme.colors.text, style = if (compact) type.title else type.display)
    }
}

/** Every skill by name, with a search box and "New skill". */
@OptIn(FlowPreview::class)
@Composable
private fun SkillList(ui: FeedUi, skills: SkillsState, modifier: Modifier) {
    val colors = AgentTheme.colors
    val search = remember { TextFieldState(skills.query) }
    LaunchedEffect(search) {
        snapshotFlow { search.text.toString() }.debounce(250).collect { ui.emit(FeedEvent.Skills(SkillsAction.Search(it.trim()))) }
    }
    Column(modifier.padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).clip(AgentTheme.shapes.medium).background(colors.surfaceSunken).border(1.dp, colors.border, AgentTheme.shapes.medium).padding(horizontal = 10.dp)) {
                TextInput(search, "Search skills", "Search skills", Modifier.fillMaxWidth())
            }
            IconAction(Icons.Plus, "New skill", Modifier.padding(start = 6.dp)) { ui.newSkill() }
        }
        (skills.listProblem ?: skills.problem.takeIf { skills.open == null })?.let { Warning(it) }
        Spacer(Modifier.height(8.dp))
        when {
            !skills.loaded -> MetaText("Reading skills…", Modifier.padding(vertical = 8.dp))
            skills.skills.isEmpty() && skills.query.isNotBlank() -> MetaText("No skill has “${skills.query}”.", Modifier.padding(vertical = 8.dp))
            skills.skills.isEmpty() -> Text(
                "No skills yet. A skill is a set of instructions for a job, like a recipe card, that every agent on the team can follow. " +
                    "Any agent can write one, and so can you: press +.",
                Modifier.padding(vertical = 8.dp),
                color = colors.textMuted,
                style = AgentTheme.type.body,
            )
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
            items(skills.skills, key = { it.name }) { skill ->
                val chosen = skills.open?.name == skill.name && ui.skillDraft == null
                val shape = AgentTheme.shapes.medium
                val off = if (skill.enabled) "" else ", off"
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(if (chosen) colors.text.copy(alpha = if (colors.isDark) 0.12f else 0.06f) else colors.background.copy(alpha = 0f))
                        .pressable("${skill.name}$off, ${skill.description}, changed by ${skill.changedBy} ${skill.changedAgo}", shape) {
                            ui.openSkill(skill.name)
                        }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(skill.name, Modifier.weight(1f, fill = false), color = if (skill.enabled) colors.text else colors.textMuted, style = AgentTheme.type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (!skill.enabled) OffMark(Modifier.padding(start = 8.dp))
                    }
                    Text(skill.description, color = colors.textMuted, style = AgentTheme.type.meta, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    MetaText("${skill.changedBy} · ${skill.changedAgo}")
                }
            }
        }
    }
}

@Composable
private fun OffMark(modifier: Modifier = Modifier) {
    MetaText(
        "Off",
        modifier.clip(AgentTheme.shapes.pill).border(1.dp, AgentTheme.colors.borderStrong, AgentTheme.shapes.pill).padding(horizontal = 7.dp),
        color = AgentTheme.colors.textMuted,
    )
}

/** A line that must be read in full, so it wraps on a narrow screen. */
@Composable
private fun Note(text: String, modifier: Modifier = Modifier, color: Color = AgentTheme.colors.textMuted) {
    Text(text, modifier, color = color, style = AgentTheme.type.meta)
}

@Composable
private fun Warning(text: String) {
    Note(text, Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }, AgentTheme.colors.error)
}

/** The right-hand side: the form, or the skill, its history or an old version. */
@Composable
private fun SkillArea(ui: FeedUi, skills: SkillsState, phone: Boolean, modifier: Modifier) {
    val open = skills.open
    val draft = ui.skillDraft
    Column(modifier.padding(horizontal = if (phone) 16.dp else 24.dp)) {
        if (phone && draft == null) {
            Row(Modifier.padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconAction(Icons.Back, "All skills") { ui.emit(FeedEvent.Skills(SkillsAction.Close)) }
                MetaText("All skills", Modifier.padding(start = 2.dp), color = AgentTheme.colors.textMuted)
            }
        }
        val conflict = skills.conflict
        val deleted = draft != null && deletedUnder(draft, skills)
        // The merge screen goes with the skill, so what was typed there moves to the form.
        if (deleted) LaunchedEffect(draft) { draft?.keepMerge() }
        when {
            draft != null && conflict != null && !deleted -> Merge(ui, skills, draft, conflict, phone)
            draft != null -> SkillEditor(ui, skills, draft, phone)
            open == null -> MetaText("Opening…", Modifier.padding(top = 12.dp))
            open.viewing != null -> OldVersion(ui, skills, open, open.viewing)
            open.history != null -> History(ui, skills, open)
            else -> SkillReader(ui, skills, open)
        }
    }
}

/** The skill the form is editing has been deleted. */
private fun deletedUnder(draft: SkillDraft, skills: SkillsState) = draft.base != null && skills.gone == draft.base.name

/** A skill as it reads: what it is for, its instructions, its other files. */
@Composable
private fun SkillReader(ui: FeedUi, skills: SkillsState, open: OpenSkill) {
    val colors = AgentTheme.colors
    var confirmDelete by remember(open.name) { mutableStateOf(false) }
    var reading by remember(open.name) { mutableStateOf<String?>(null) }
    val pieces = rememberDocPieces(open.instructions, emptyMap())
    val others = open.files.filter { it.path != MainFile }
    LazyColumn(Modifier.fillMaxSize()) {
        item(key = "head") {
            Column {
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(open.name, Modifier.weight(1f).semantics { heading() }, color = colors.text, style = AgentTheme.type.title)
                    AppButton("Edit", ButtonTone.Secondary, icon = Icons.Pencil) { ui.editSkill(open) }
                    IconAction(Icons.Clock, "History", Modifier.padding(start = 4.dp)) { ui.emit(FeedEvent.Skills(SkillsAction.History(true))) }
                    if (open.canManage) IconAction(Icons.Trash, "Delete skill", Modifier.padding(start = 2.dp)) { confirmDelete = true }
                }
                MetaText("Version ${open.version} · changed by ${open.savedBy}${if (open.savedByAgent) " (agent)" else ""} · ${open.savedAgo}")
                if (open.canManage) {
                    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OnSwitch(open.enabled) { ui.emit(FeedEvent.Skills(SkillsAction.SetEnabled(it))) }
                    }
                } else if (!open.enabled) {
                    Row(Modifier.padding(top = 8.dp)) { OffMark() }
                }
                if (!open.enabled) Note("Switched off: agents don't see it.", Modifier.padding(top = 4.dp))
                skills.problem?.let { Warning(it) }
                Spacer(Modifier.height(10.dp))
                Text(open.description, color = colors.text, style = AgentTheme.type.body)
                Spacer(Modifier.height(16.dp))
                SectionLabel("Instructions")
                Spacer(Modifier.height(6.dp))
                if (open.instructions.isBlank()) MetaText("No instructions yet.", color = colors.textMuted)
            }
        }
        if (open.instructions.isNotBlank()) docBody(pieces, emptyMap())
        if (others.isNotEmpty()) {
            item(key = "files-label") {
                Column {
                    Spacer(Modifier.height(20.dp))
                    SectionLabel("Other files")
                    Spacer(Modifier.height(6.dp))
                }
            }
            items(others, key = { "file-" + it.path }) { file ->
                FileRow(file, open = reading == file.path) { reading = if (reading == file.path) null else file.path }
            }
        }
        item(key = "end") { Spacer(Modifier.height(24.dp)) }
    }
    if (confirmDelete) {
        Ask(
            title = "Delete “${open.name}”?",
            text = "It goes for everyone on the team, with its history.",
            keep = "Cancel",
            go = "Delete",
            onKeep = { confirmDelete = false },
            onGo = { confirmDelete = false; ui.emit(FeedEvent.Skills(SkillsAction.Delete)) },
        )
    }
}

@Composable
private fun OnSwitch(on: Boolean, set: (Boolean) -> Unit) {
    val colors = AgentTheme.colors
    val shape = AgentTheme.shapes.pill
    Row(
        Modifier.clip(AgentTheme.shapes.medium)
            .pressable(if (on) "On. Switch this skill off" else "Off. Switch this skill on", AgentTheme.shapes.medium, role = Role.Switch) { set(!on) }
            .heightIn(min = 44.dp)
            .padding(end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.width(36.dp).height(20.dp).clip(shape)
                .background(if (on) colors.accent else colors.surfaceSunken)
                .border(1.dp, if (on) colors.accent else colors.borderStrong, shape)
                .padding(2.dp),
            contentAlignment = if (on) Alignment.CenterEnd else Alignment.CenterStart,
        ) {
            Box(Modifier.width(16.dp).height(16.dp).clip(AgentTheme.shapes.pill).background(if (on) colors.onAccent else colors.textMuted))
        }
        Text(if (on) "On" else "Off", Modifier.padding(start = 8.dp), color = colors.text, style = AgentTheme.type.label)
    }
}

/** A file beside SKILL.md: tap to read it. */
@Composable
private fun FileRow(file: SkillFile, open: Boolean, toggle: () -> Unit) {
    val colors = AgentTheme.colors
    val shape = AgentTheme.shapes.small
    Column {
        Row(
            Modifier.fillMaxWidth().clip(shape)
                .pressable(if (open) "Hide ${file.path}" else "Read ${file.path}", shape, onClick = toggle)
                .heightIn(min = 40.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            androidx.compose.material3.Icon(Icons.File, null, tint = colors.textMuted, modifier = Modifier.width(16.dp).height(16.dp))
            Text(file.path, Modifier.padding(start = 8.dp).weight(1f), color = colors.accent, style = AgentTheme.type.code)
            if (file.executable) MetaText("script", color = colors.textMuted)
        }
        if (open) TextPanel(file.path, file.content, Modifier.fillMaxWidth().padding(bottom = 8.dp))
    }
}

@Composable
private fun Ask(title: String, text: String, keep: String, go: String, onKeep: () -> Unit, onGo: () -> Unit) {
    val colors = AgentTheme.colors
    AlertDialog(
        onDismissRequest = onKeep,
        containerColor = colors.surfaceRaised,
        titleContentColor = colors.text,
        textContentColor = colors.textMuted,
        shape = AgentTheme.shapes.large,
        title = { Text(title, style = AgentTheme.type.title) },
        text = { Text(text, style = AgentTheme.type.body) },
        dismissButton = { AppButton(keep, ButtonTone.Secondary, onClick = onKeep) },
        confirmButton = { AppButton(go, ButtonTone.Destructive, onClick = onGo) },
    )
}

/**
 * A new skill, or a change to one. Cmd+S or Ctrl+S saves. A save names the version the editing
 * started from, so one someone else beat asks to merge.
 */
@OptIn(FlowPreview::class)
@Composable
private fun SkillEditor(ui: FeedUi, skills: SkillsState, draft: SkillDraft, phone: Boolean) {
    val colors = AgentTheme.colors
    val base = draft.base
    var preview by remember(draft) { mutableStateOf(draft.instructions.text.toString()) }
    LaunchedEffect(draft) { snapshotFlow { draft.instructions.text.toString() }.debounce(200).collect { preview = it } }
    var tab by remember { mutableStateOf("Write") }
    val name = draft.name.text.toString()
    val description = draft.description.text.toString()
    val nameProblem = if (base == null) skillNameProblem(name) else null
    val descriptionProblem = skillDescriptionProblem(description)
    val deleted = deletedUnder(draft, skills)
    val ready = !skills.saving && !deleted && nameProblem == null && descriptionProblem == null
    val save = {
        if (ready) {
            val done = { if (ui.skillDraft === draft) ui.skillDraft = null }
            val instructions = draft.instructions.text.toString()
            val note = draft.note.text.toString()
            ui.emit(
                FeedEvent.Skills(
                    if (base == null) SkillsAction.Create(name, description.trim(), instructions, note, done)
                    else SkillsAction.Save(base.name, description.trim(), instructions, note, base.version, done),
                ),
            )
        }
    }
    val keys = Modifier.onPreviewKeyEvent { e ->
        if (e.type == KeyEventType.KeyDown && e.key == Key.S && (e.isMetaPressed || e.isCtrlPressed)) { save(); true } else false
    }
    // The fields and the words scroll together on a phone, where the keyboard leaves little room.
    val scroll = if (phone) Modifier.verticalScroll(rememberScrollState()) else Modifier
    Column(Modifier.fillMaxSize().then(keys).then(scroll)) {
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(base?.let { "Edit ${it.name}" } ?: "New skill", Modifier.weight(1f).semantics { heading() }, color = colors.text, style = AgentTheme.type.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            AppButton(if (skills.saving) "Saving…" else "Save", ButtonTone.Primary, enabled = ready) { save() }
            AppButton("Cancel", ButtonTone.Quiet) { ui.leaveSkillDraft() }
        }
        val open = skills.open
        if (base != null && open != null && open.name == base.name && open.version > base.version) {
            Note(
                "Someone saved version ${open.version} while you were editing. Saving will show both, to merge.",
                Modifier.padding(top = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
                color = colors.waiting,
            )
        }
        if (deleted) {
            Warning("“${base?.name}” was deleted while you were editing. What you typed is still here.")
            AppButton("Save as a new skill", ButtonTone.Secondary, modifier = Modifier.padding(top = 6.dp)) { ui.saveAsNewSkill(draft) }
        }
        skills.saveProblem?.let { Warning(it) }
        Spacer(Modifier.height(10.dp))
        val free = !skills.saving
        if (base == null) {
            BoxedField("Name", draft.name, "Name of the skill", "release-notes", enabled = free)
            // Said once they have typed, not to an empty form.
            if (name.isNotEmpty() && nameProblem != null) Warning(nameProblem)
            else Note("Small letters, numbers and hyphens. It can't be changed later.", Modifier.padding(top = 4.dp))
            Spacer(Modifier.height(10.dp))
        }
        BoxedField("Description", draft.description, "Description", "One line: what it does and when to use it", maxLength = 1024, enabled = free)
        if (description.isNotEmpty() && descriptionProblem != null) Warning(descriptionProblem)
        Spacer(Modifier.height(10.dp))
        BoxedField("What changed (optional)", draft.note, "What changed", "A short note for the history", enabled = free)
        Spacer(Modifier.height(12.dp))
        SectionLabel("Instructions")
        Spacer(Modifier.height(6.dp))
        if (phone) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip("Write", selected = tab == "Write") { tab = "Write" }
                Chip("Preview", selected = tab == "Preview") { tab = "Preview" }
            }
            Spacer(Modifier.height(8.dp))
            val box = Modifier.height(320.dp).fillMaxWidth()
            if (tab == "Write") EditorBox(draft.instructions, box, spoken = "Instructions", enabled = free)
            else PreviewBox(preview, emptyMap(), emptyList(), box)
        } else {
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                EditorBox(draft.instructions, Modifier.weight(1f).fillMaxHeight(), spoken = "Instructions", enabled = free)
                PreviewBox(preview, emptyMap(), emptyList(), Modifier.weight(1f).fillMaxHeight())
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

/**
 * Someone saved first: their words and this person's, and boxes to merge them in, which save on top
 * of theirs.
 */
@Composable
private fun Merge(ui: FeedUi, skills: SkillsState, draft: SkillDraft, conflict: SkillConflict, phone: Boolean) {
    val colors = AgentTheme.colors
    val words = draft.mergeOf(conflict)
    val description = words.description
    val merged = words.instructions
    val free = !skills.saving
    Column(Modifier.fillMaxSize()) {
        // The words scroll; the buttons stay put under them, in reach on a phone.
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Spacer(Modifier.height(8.dp))
            Text("${conflict.theirsBy} saved this skill while you were editing", Modifier.semantics { heading() }, color = colors.text, style = AgentTheme.type.title)
            Note(
                "Nothing was overwritten. Their version ${conflict.theirsVersion} is shown first, then yours. Merge them below, then save.",
                Modifier.padding(top = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
            skills.saveProblem?.let { Warning(it) }
            Spacer(Modifier.height(10.dp))
            val sides = @Composable { m: Modifier ->
                TextPanel("Theirs (version ${conflict.theirsVersion})", conflict.theirsDescription + "\n\n" + conflict.theirsInstructions, m)
                TextPanel("Yours", conflict.mineDescription + "\n\n" + conflict.mineInstructions, m)
            }
            if (phone) Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { sides(Modifier.fillMaxWidth()) }
            else Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { sides(Modifier.weight(1f)) }
            Spacer(Modifier.height(14.dp))
            SectionLabel("Merged")
            Spacer(Modifier.height(6.dp))
            BoxedField("Description", description, "Description", "One line: what it does and when to use it", maxLength = 1024, enabled = free)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip("Start from theirs", selected = false) {
                    if (!free) return@Chip
                    description.setTextAndPlaceCursorAtEnd(conflict.theirsDescription)
                    merged.setTextAndPlaceCursorAtEnd(conflict.theirsInstructions)
                }
                Chip("Start from yours", selected = false) {
                    if (!free) return@Chip
                    description.setTextAndPlaceCursorAtEnd(conflict.mineDescription)
                    merged.setTextAndPlaceCursorAtEnd(conflict.mineInstructions)
                }
            }
            Spacer(Modifier.height(6.dp))
            EditorBox(merged, Modifier.fillMaxWidth().heightIn(min = 200.dp, max = 480.dp), spoken = "Merged instructions", enabled = free)
            Spacer(Modifier.height(10.dp))
        }
        Row(Modifier.padding(top = 10.dp, bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val ready = !skills.saving && skillDescriptionProblem(description.text.toString()) == null
            AppButton(if (skills.saving) "Saving…" else "Save merged", ButtonTone.Primary, enabled = ready) {
                ui.emit(
                    FeedEvent.Skills(
                        SkillsAction.Save(draft.base?.name.orEmpty(), description.text.toString().trim(), merged.text.toString(), conflict.mineNote, conflict.theirsVersion) {
                            if (ui.skillDraft === draft) ui.skillDraft = null
                        },
                    ),
                )
            }
            AppButton("Drop mine, keep theirs", ButtonTone.Secondary) { ui.leaveSkillDraft(force = true) }
        }
    }
}

/** Every kept version, newest first: who saved it, when and why. */
@Composable
private fun History(ui: FeedUi, skills: SkillsState, open: OpenSkill) {
    val colors = AgentTheme.colors
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("History of “${open.name}”", Modifier.weight(1f).semantics { heading() }, color = colors.text, style = AgentTheme.type.title)
            AppButton("Done", ButtonTone.Secondary) { ui.emit(FeedEvent.Skills(SkillsAction.History(false))) }
        }
        Note("The newest 50 saves are kept. Open one to read it or put it back.")
        skills.problem?.let { Warning(it) }
        Spacer(Modifier.height(8.dp))
        val history = open.history.orEmpty()
        if (history.isEmpty()) MetaText("Reading its history…")
        LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
            items(history, key = { it.version }) { v ->
                val shape = AgentTheme.shapes.medium
                val restored = v.restoredFrom?.let { " · restored version $it" } ?: ""
                val now = if (v.version == open.version) " · now" else ""
                Column(
                    Modifier.fillMaxWidth().clip(shape)
                        .pressable("Version ${v.version}, saved by ${v.savedBy} ${v.savedAgo}$restored. ${v.note}", shape) { ui.emit(FeedEvent.Skills(SkillsAction.ViewVersion(v.version))) }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    Text("Version ${v.version}$now", color = colors.text, style = AgentTheme.type.label)
                    if (v.note.isNotEmpty()) Text(v.note, color = colors.text, style = AgentTheme.type.meta)
                    MetaText("${v.savedBy}${if (v.savedByAgent) " (agent)" else ""} · ${v.savedAgo}$restored")
                }
            }
        }
    }
}

/** One old version, as it read then, with Restore. */
@Composable
private fun OldVersion(ui: FeedUi, skills: SkillsState, open: OpenSkill, v: ViewedSkill) {
    val colors = AgentTheme.colors
    var reading by remember(v.version) { mutableStateOf<String?>(null) }
    val pieces = rememberDocPieces(v.instructions, emptyMap())
    val others = v.files.filter { it.path != MainFile }
    LazyColumn(Modifier.fillMaxSize()) {
        item(key = "head") {
            Column {
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Version ${v.version}", Modifier.semantics { heading() }, color = colors.text, style = AgentTheme.type.title)
                        MetaText("Saved by ${v.savedBy} · ${v.savedAgo}")
                    }
                    if (open.canManage && v.version != open.version) {
                        AppButton(if (skills.saving) "Restoring…" else "Restore", ButtonTone.Primary, enabled = !skills.saving) {
                            ui.emit(FeedEvent.Skills(SkillsAction.Restore(v.version)))
                        }
                    }
                    AppButton("Back", ButtonTone.Quiet) { ui.emit(FeedEvent.Skills(SkillsAction.ViewVersion(null))) }
                }
                skills.problem?.let { Warning(it) }
                Spacer(Modifier.height(10.dp))
                Text(v.description, color = colors.text, style = AgentTheme.type.body)
                Spacer(Modifier.height(16.dp))
                SectionLabel("Instructions")
                Spacer(Modifier.height(6.dp))
                if (v.instructions.isBlank()) MetaText("No instructions.", color = colors.textMuted)
            }
        }
        if (v.instructions.isNotBlank()) docBody(pieces, emptyMap())
        items(others, key = { "file-" + it.path }) { file ->
            FileRow(file, open = reading == file.path) { reading = if (reading == file.path) null else file.path }
        }
        item(key = "end") { Spacer(Modifier.height(24.dp)) }
    }
}
