package dev.wildware.agents.app.feed

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.design.pressable

/*
 * Who hears a thread (docs/THREAD_FOLLOWERS.md): a quiet "Who hears this" line under "Handled by",
 * and a list the owner can add agents to or take them off. It is read when opened and again when
 * the stream says it changed; nothing is polled.
 */

/** An agent that hears the thread, or could. [viaChannel]: hears it through its channel, so it can't be taken off alone. */
@Immutable
data class Follower(
    val agentId: String,
    val name: String,
    val viaChannel: Boolean,
    val canRemove: Boolean,
    val hue: Int = 0,
)

/** The open list. */
@Immutable
data class FollowState(
    val kind: String,
    val id: String,
    val title: String,
    val loaded: Boolean = false,
    val saving: Boolean = false,
    val followers: List<Follower> = emptyList(),
    val candidates: List<Follower> = emptyList(),
    val problem: String? = null,
)

/** "Who hears this": opens the list. */
@Composable
internal fun ThreadFollowersLink(item: Threaded, modifier: Modifier = Modifier) {
    val ui = LocalFeedUi.current ?: return
    val open = remember(ui, item.id) { { ui.emit(FeedEvent.OpenFollowers(item.id)); Unit } }
    val shape = AgentTheme.shapes.small
    Row(
        modifier.clip(shape).pressable("Who hears this thread", shape, role = Role.Button, onClick = open).semantics { testTag = "thread-followers-link" }.padding(horizontal = 4.dp, vertical = 2.dp),
    ) {
        MetaText("Who hears this", color = AgentTheme.colors.accent)
    }
}

/** The list while it is open; it reads only its own part of the feed's state. */
@Composable
fun FollowersPickerHost(ui: FeedUi, safeArea: SafeArea) {
    val open = ui.state.follow ?: return
    FollowersPicker(ui, open, safeArea)
}

@Composable
private fun FollowersPicker(ui: FeedUi, state: FollowState, safeArea: SafeArea) {
    val colors = AgentTheme.colors
    val close = { ui.emit(FeedEvent.CloseFollowers) }
    PickerPanel("Who hears this", safeArea, close) {
        Text("Who hears this thread", Modifier.padding(horizontal = 16.dp).semantics { heading() }, color = colors.text, style = AgentTheme.type.label)
        MetaText(state.title, Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
        if (!state.loaded) MetaText("Loading…", Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
            items(state.followers, key = { "f-" + it.agentId }) { f ->
                Row(Modifier.fillMaxWidth().semantics { testTag = "follower-${f.name}" }.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Avatar(Author.Person(f.name, f.name, f.hue), 24.dp)
                    Column(Modifier.padding(start = 10.dp).weight(1f)) {
                        Text(f.name, color = colors.text, style = AgentTheme.type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        MetaText(if (f.viaChannel) "Hears it through its channel" else "Follows this thread")
                    }
                    if (f.canRemove && !state.saving) {
                        val shape = AgentTheme.shapes.small
                        Text(
                            "Remove",
                            Modifier.clip(shape).pressable("Remove ${f.name}", shape, role = Role.Button) { ui.emit(FeedEvent.SetFollower(f.agentId, false)) }.semantics { testTag = "remove-${f.name}" }.padding(8.dp),
                            color = colors.accent,
                            style = AgentTheme.type.label,
                        )
                    }
                }
            }
            if (state.loaded && state.candidates.isNotEmpty()) {
                item(key = "add-title") { MetaText("Add an agent", Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) }
            }
            items(state.candidates, key = { "c-" + it.agentId }) { c ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .then(if (!state.saving) Modifier.pressable("Add ${c.name}", AgentTheme.shapes.small, role = Role.Button) { ui.emit(FeedEvent.SetFollower(c.agentId, true)) } else Modifier)
                        .semantics { testTag = "add-${c.name}" }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Avatar(Author.Person(c.name, c.name, c.hue), 24.dp)
                    Text(c.name, Modifier.padding(start = 10.dp).weight(1f), color = colors.text, style = AgentTheme.type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    MetaText("Add")
                }
            }
        }
        state.problem?.let { MetaText(it, Modifier.padding(horizontal = 16.dp, vertical = 6.dp), color = colors.error) }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            MetaText(if (state.saving) "Saving…" else "", Modifier.weight(1f))
            PickerButton("Close", primary = false, onClick = close)
        }
    }
}
