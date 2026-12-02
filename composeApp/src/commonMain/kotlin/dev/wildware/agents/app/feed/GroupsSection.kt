package dev.wildware.agents.app.feed

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.design.Icons

/** Which group is being edited: a new one has no id. */
private const val NEW_GROUP = ""

/**
 * The groups on the People screen: people and agents mentioned together with one @name. Everyone
 * sees them; owners and admins make, change and delete them.
 */
@Composable
internal fun GroupsSection(ui: FeedUi, team: TeamState, groups: List<GroupRow>) {
    val colors = AgentTheme.colors
    var editing by remember { mutableStateOf<String?>(null) }
    SettingsHeading("Groups")
    if (groups.isEmpty()) {
        MetaText("Mention several people and agents with one @name.", Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = colors.textMuted)
    }
    val names = memberNames(ui, team)
    groups.forEach { group ->
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("@${group.name}", color = colors.text, style = AgentTheme.type.body, maxLines = 1)
                val who = group.members.mapNotNull { names[it] }.joinToString(", ")
                Text(
                    listOf(group.size, who).filter { it.isNotEmpty() }.joinToString(" · "),
                    color = colors.textMuted, style = AgentTheme.type.meta, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            if (team.canManage) {
                AppButton(if (editing == group.id) "Close" else "Edit", ButtonTone.Quiet, enabled = team.busy == null) {
                    editing = if (editing == group.id) null else group.id
                }
            }
        }
        if (team.canManage && editing == group.id) GroupForm(ui, team, group, names, onDone = { editing = null })
    }
    if (team.canManage) {
        if (editing == NEW_GROUP) {
            GroupForm(ui, team, null, names, onDone = { editing = null })
        } else {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                AppButton("New group", ButtonTone.Secondary, icon = Icons.Plus, enabled = team.busy == null, onClick = { editing = NEW_GROUP })
            }
        }
    }
}

/** Everyone who can be in a group, people first, by what a group member is. */
private fun memberNames(ui: FeedUi, team: TeamState): Map<GroupMemberRow, String> {
    val people = team.people.filter { !it.removed }.associate { GroupMemberRow(it.id, agent = false) to it.name }
    val agents = ui.state.mentionable.filter { it.kind == MentionKind.Agent && it.id != null }
        .sortedBy { it.name.lowercase() }
        .associate { GroupMemberRow(it.id!!, agent = true) to it.name }
    return people + agents
}

/** A group's name and who is in it, ticked from the team's people and agents. */
@Composable
private fun GroupForm(ui: FeedUi, team: TeamState, group: GroupRow?, names: Map<GroupMemberRow, String>, onDone: () -> Unit) {
    val colors = AgentTheme.colors
    val shape = AgentTheme.shapes.medium
    val name = remember(group?.id) { TextFieldState(group?.name.orEmpty()) }
    var ticked by remember(group?.id) { mutableStateOf(group?.members.orEmpty().toSet()) }
    var confirming by remember(group?.id) { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(shape)
            .background(colors.surfaceSunken)
            .border(1.dp, colors.border, shape)
            .padding(vertical = 12.dp),
    ) {
        Column(Modifier.padding(horizontal = 12.dp)) {
            BoxedField("Group name", name, "Group name", "design")
        }
        listOf(false to "People", true to "Agents").forEach { (agents, title) ->
            val choices = names.filterKeys { it.agent == agents }
            if (choices.isNotEmpty()) {
                SettingsHeading(title)
                choices.forEach { (member, label) ->
                    CheckRow(label, member in ticked, enabled = team.busy == null) {
                        ticked = if (member in ticked) ticked - member else ticked + member
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 12.dp), horizontalArrangement = Arrangement.End) {
            AppButton("Cancel", ButtonTone.Secondary, onClick = onDone)
            Spacer(Modifier.width(8.dp))
            AppButton("Save group", ButtonTone.Primary, enabled = team.busy == null && name.text.isNotBlank()) {
                ui.emit(FeedEvent.SaveMemberGroup(group?.id, name.text.toString(), ticked.toList()))
                onDone()
            }
        }
        if (group != null) {
            Column(Modifier.padding(horizontal = 12.dp).padding(top = 12.dp)) {
                if (!confirming) {
                    AppButton("Delete group", ButtonTone.Destructive, enabled = team.busy == null) { confirming = true }
                } else {
                    Text("Delete @${group.name}? Messages that already mentioned it stay as they are.", color = colors.text, style = AgentTheme.type.body)
                    Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.End) {
                        AppButton("Keep", ButtonTone.Secondary) { confirming = false }
                        Spacer(Modifier.width(8.dp))
                        AppButton("Delete", ButtonTone.Destructive) {
                            ui.emit(FeedEvent.DeleteMemberGroup(group.id))
                            onDone()
                        }
                    }
                }
            }
        }
    }
}
